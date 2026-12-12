"""Nacos 服务注册与发现（v1 OpenAPI）。

链路位置：
- 注册：应用启动时 ``main.lifespan`` 调 ``start()``，后台循环注册 + 每 5 秒心跳；关闭时 ``stop()`` 注销。
  Java 聊天服务、管理后台据此按服务名 ``zhiwei-ai`` 发现本服务，不再写死地址；
- 发现：``JavaClient`` 每次请求前调 ``resolve()``，把 ``zhiwei-knowledge`` 等服务名解析成实例地址。

为什么用 v1 HTTP OpenAPI 而不是 nacos-sdk-python：本服务只需要注册、心跳、查实例三件事，
HTTP 接口足够且协议直观；Nacos 2.x 仍完整支持 v1 接口（临时实例靠客户端心跳保活）。

降级原则：Nacos 只是"找地址"的手段，不能成为单点。注册失败在后台重试；
发现失败回退到 ``Settings`` 中的静态地址，问答与解析链路不受影响。
"""
from __future__ import annotations

import asyncio
import itertools
import json
import logging
import time
from dataclasses import dataclass, field
from typing import Callable

import httpx

from app.core.config import Settings
from app.services.nacos_auth import NacosAuth

logger = logging.getLogger(__name__)

# Java 各服务在 Nacos 中的服务名，与各模块 spring.application.name 一致
KNOWLEDGE_SERVICE = "zhiwei-knowledge"
CHAT_SERVICE = "zhiwei-chat"
USER_SERVICE = "zhiwei-user"
ADMIN_SERVICE = "zhiwei-admin"

# 心跳间隔，单位秒。Nacos 默认 15 秒无心跳标记不健康、30 秒剔除，5 秒一跳留足余量
HEARTBEAT_SECONDS = 5.0
# 实例列表缓存时长，单位秒：既避免每次调用 Java 都多一次 Nacos 往返，
# 又保证 Java 实例上下线后最多 10 秒就能感知
CACHE_SECONDS = 10.0
# 同一服务"回退到静态地址"告警的最小间隔，单位秒。Nacos 挂掉时每次请求都会回退，不节流会刷屏
WARN_INTERVAL_SECONDS = 60.0
# Nacos 业务码：实例不存在（被剔除或 Nacos 重启丢失了临时实例），需要重新注册
RESOURCE_NOT_FOUND = 20404
# 访问 Nacos 的超时。必须远小于工具超时：Nacos 不通时要尽快回退，而不是把整个工具时间耗光
_NACOS_TIMEOUT = 3.0


@dataclass
class _CacheEntry:
    """单个服务的实例缓存。

    Attributes:
        urls: 健康实例的 ``http://ip:port`` 列表；为空表示上次查询失败或没有健康实例，
            此时走静态地址。失败结果也缓存，Nacos 宕机时不会让每次请求都卡在连接超时上。
        expires_at: 过期时刻（``clock()`` 时间轴）。
    """

    urls: list[str] = field(default_factory=list)
    expires_at: float = 0.0


class NacosDiscovery:
    """Nacos 注册 + 发现客户端。

    状态 ``status``：
    - ``disabled``：配置关闭 Nacos；
    - ``registered``：最近一次注册或心跳成功；
    - ``unavailable``：已启用但尚未注册成功，或心跳失败（后台仍在重试）。

    线程模型：全部方法运行在同一个事件循环里，缓存与轮询计数器不需要加锁。
    """

    def __init__(self, settings: Settings, client: httpx.AsyncClient | None = None,
                 clock: Callable[[], float] = time.monotonic):
        self._settings = settings
        self._base = f"http://{settings.nacos_server_addr.strip().rstrip('/')}/nacos/v1/ns"
        # 允许注入 client：单元测试用 httpx.MockTransport 替换网络
        self._client = client or httpx.AsyncClient(timeout=_NACOS_TIMEOUT)
        # Nacos 开启鉴权时每个请求带 accessToken；没配账号时不参与
        self._auth = NacosAuth(settings.nacos_server_addr, settings.nacos_username, settings.nacos_password, clock)
        self._clock = clock
        self._task: asyncio.Task | None = None
        self._registered = False
        self._cache: dict[str, _CacheEntry] = {}
        # 每个服务一个递增计数器，取模实现轮询；itertools.count 的 next 在单线程事件循环里是原子的
        self._counters: dict[str, itertools.count] = {}
        self._last_warn: dict[str, float] = {}
        # Nacos 关闭或查不到实例时的兜底地址
        self._fallback = {
            KNOWLEDGE_SERVICE: settings.java_knowledge_url,
            CHAT_SERVICE: settings.java_chat_url,
            USER_SERVICE: settings.java_user_url,
            ADMIN_SERVICE: settings.java_admin_url,
        }

    @property
    def enabled(self) -> bool:
        """是否启用 Nacos。"""
        return self._settings.nacos_enabled

    @property
    def status(self) -> str:
        """``registered`` / ``disabled`` / ``unavailable``，供 ``/health`` 展示。"""
        if not self.enabled:
            return "disabled"
        return "registered" if self._registered else "unavailable"

    # ------------------------------------------------------------------ 生命周期

    async def start(self) -> None:
        """后台启动"注册 + 心跳"循环并立即返回：Nacos 不可用不能阻塞应用启动。"""
        if not self.enabled:
            logger.info("nacos disabled, use static java urls")
            return
        self._task = asyncio.create_task(self._run_forever(), name="nacos-heartbeat")
        logger.info("nacos registration starting server=%s service=%s instance=%s",
                    self._settings.nacos_server_addr, self._settings.service_name,
                    self._settings.instance_address)

    async def stop(self) -> None:
        """停止心跳并注销实例（尽力而为）。

        先注销再退出，Java 侧能立即把流量切走；注销失败也无妨，停止心跳后 Nacos 会在超时后剔除。
        这里不关闭 HTTP 客户端：注销之后 MQ 消费者可能还在处理消息、经 ``resolve`` 回调 Java，
        客户端由 ``close()`` 在最后统一释放。
        """
        if self._task is not None:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass
            self._task = None
        if self.enabled and self._registered:
            await self.deregister()

    async def close(self) -> None:
        """释放访问 Nacos 的连接池，应用关闭的最后一步调用。"""
        await self._client.aclose()

    async def _run_forever(self) -> None:
        """未注册时尝试注册，已注册时发心跳；任何异常只记日志，下一轮继续。"""
        while True:
            try:
                if self._registered:
                    await self.heartbeat()
                else:
                    await self.register()
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # noqa: BLE001
                # 兜底：注册/心跳内部已处理网络错误，这里只防意外异常让循环退出
                logger.warning("nacos loop error: %s", exc)
            await asyncio.sleep(HEARTBEAT_SECONDS)

    # ------------------------------------------------------------------ 注册

    async def _call(self, method: str, path: str, params: dict[str, str]) -> httpx.Response:
        """发一个 Nacos OpenAPI 请求。开启鉴权时附带 accessToken；令牌被拒（403）时重新登录再试一次。

        Raises:
            httpx.HTTPError: 网络错误或登录失败（NacosAuthError 是它的子类），调用方按"Nacos 暂时不可用"处理。
        """
        response = None
        for attempt in range(2):
            query = dict(params)
            token = await self._auth.token(self._client)
            if token:
                query["accessToken"] = token
            response = await self._client.request(method, f"{self._base}{path}", params=query)
            if response.status_code == 403 and token and attempt == 0:
                self._auth.invalidate()
                continue
            break
        return response

    def _instance_params(self) -> dict[str, str]:
        """注册 / 心跳 / 注销共用的实例定位参数。"""
        params = {
            "serviceName": self._settings.service_name,
            "groupName": self._settings.nacos_group,
            "ip": self._settings.register_ip,
            "port": str(self._settings.register_port),
            "ephemeral": "true",
        }
        # 空命名空间即 public：不传该参数，避免部分版本把空串当成一个名为 "" 的命名空间
        if self._settings.nacos_namespace:
            params["namespaceId"] = self._settings.nacos_namespace
        return params

    async def register(self) -> bool:
        """``POST /nacos/v1/ns/instance`` 注册临时实例。

        metadata 带上版本与是否离线模式，运维在 Nacos 控制台就能看出每个实例的能力差异。

        Returns:
            是否注册成功。失败只记告警，由后台循环重试。
        """
        params = self._instance_params()
        params.update({
            "weight": "1",
            "enabled": "true",
            "healthy": "true",
            "metadata": json.dumps({"version": "1.0.0"}),
        })
        try:
            response = await self._call("POST", "/instance", params)
            response.raise_for_status()
        except httpx.HTTPError as exc:
            if self._registered or self._should_warn("__register__"):
                logger.warning("nacos register failed, will retry: %s", exc)
            self._registered = False
            return False
        if not self._registered:
            logger.info("nacos registered %s -> %s", self._settings.service_name,
                        self._settings.instance_address)
        self._registered = True
        return True

    async def heartbeat(self) -> None:
        """``PUT /nacos/v1/ns/instance/beat`` 续约。

        Nacos 回复 ``code=20404`` 说明实例已不存在（如 Nacos 重启丢了临时实例），立即重新注册；
        网络错误只记告警并把状态标为 unavailable，下一轮继续心跳——不能因为 Nacos 抖动就停止续约。
        """
        group = self._settings.nacos_group
        params = self._instance_params()
        params["beat"] = json.dumps({
            "serviceName": f"{group}@@{self._settings.service_name}",
            "ip": self._settings.register_ip,
            "port": self._settings.register_port,
            "cluster": "DEFAULT",
            "scheduled": True,
            "weight": 1,
            "metadata": {},
        })
        try:
            response = await self._call("PUT", "/instance/beat", params)
            response.raise_for_status()
        except httpx.HTTPError as exc:
            logger.warning("nacos heartbeat failed: %s", exc)
            # 心跳失败后重新走注册：Nacos 恢复后第一轮就能把实例补回去
            self._registered = False
            return
        try:
            code = response.json().get("code")
        except (ValueError, AttributeError):
            code = None
        if code == RESOURCE_NOT_FOUND:
            logger.warning("nacos instance not found, re-register")
            self._registered = False
            await self.register()

    async def deregister(self) -> None:
        """``DELETE /nacos/v1/ns/instance`` 注销实例，失败只记日志。"""
        try:
            response = await self._call("DELETE", "/instance", self._instance_params())
            response.raise_for_status()
            logger.info("nacos deregistered %s", self._settings.instance_address)
        except Exception as exc:  # noqa: BLE001
            # 关闭流程中尽力而为，任何异常都不能阻断后续的资源释放
            logger.warning("nacos deregister failed: %s", exc)
        finally:
            self._registered = False

    # ------------------------------------------------------------------ 发现

    async def resolve(self, service_name: str, fallback: str | None = None) -> str:
        """把服务名解析成一个实例根地址，如 ``http://192.168.1.5:8082``（不带末尾斜杠）。

        在 10 秒缓存的健康实例间轮询，分摊到 Java 多实例上。Nacos 关闭、不可达或没有健康实例时
        返回静态地址并节流告警——调用方拿到的永远是一个可用的 URL，不会因为发现失败而抛异常。

        Args:
            service_name: Nacos 服务名，如 ``zhiwei-knowledge``。
            fallback: 静态兜底地址；为 None 时按服务名取 ``Settings`` 中对应的地址。
        """
        static = (fallback or self._fallback.get(service_name, "")).rstrip("/")
        if not self.enabled:
            return static

        entry = self._cache.get(service_name)
        now = self._clock()
        if entry is None or entry.expires_at <= now:
            urls = await self._fetch_instances(service_name)
            if urls is None:
                # 查询失败：有旧缓存就继续用旧实例（Java 实例大概率还活着），否则走静态地址
                urls = entry.urls if entry else []
            entry = _CacheEntry(urls, now + CACHE_SECONDS)
            self._cache[service_name] = entry

        if not entry.urls:
            if self._should_warn(service_name):
                logger.warning("no healthy instance of %s from nacos, fallback to %s", service_name, static)
            return static
        counter = self._counters.setdefault(service_name, itertools.count())
        return entry.urls[next(counter) % len(entry.urls)]

    async def _fetch_instances(self, service_name: str) -> list[str] | None:
        """``GET /nacos/v1/ns/instance/list`` 查健康实例。

        Returns:
            健康且启用的实例地址列表（可能为空）；网络错误或响应异常时返回 None，与"确实没有实例"区分开。
        """
        params = {
            "serviceName": service_name,
            "groupName": self._settings.nacos_group,
            "healthyOnly": "true",
        }
        if self._settings.nacos_namespace:
            params["namespaceId"] = self._settings.nacos_namespace
        try:
            response = await self._call("GET", "/instance/list", params)
            response.raise_for_status()
            hosts = response.json().get("hosts") or []
        except Exception as exc:  # noqa: BLE001
            # 发现失败一律降级（含客户端已关闭等非 HTTP 异常），不能让找地址这一步把业务调用打断
            if self._should_warn(f"__list__{service_name}"):
                logger.warning("nacos query %s failed: %s", service_name, exc)
            return None
        urls = []
        for host in hosts:
            # healthyOnly 已在服务端过滤，这里再挡一次被手工下线（enabled=false）或权重为 0 的实例
            if not host.get("healthy", True) or not host.get("enabled", True):
                continue
            if float(host.get("weight", 1) or 0) <= 0:
                continue
            ip, port = host.get("ip"), host.get("port")
            if ip and port:
                urls.append(f"http://{ip}:{port}")
        return urls

    def _should_warn(self, key: str) -> bool:
        """同一个 key 每 ``WARN_INTERVAL_SECONDS`` 秒最多告警一次。"""
        now = self._clock()
        last = self._last_warn.get(key)
        if last is not None and now - last < WARN_INTERVAL_SECONDS:
            return False
        self._last_warn[key] = now
        return True
