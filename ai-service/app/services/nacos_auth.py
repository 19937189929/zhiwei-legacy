"""Nacos 鉴权：账号密码换 accessToken，缓存到快过期再换。

Nacos 开启鉴权（``nacos.core.auth.enabled=true``）后，OpenAPI 的每个请求都要带 ``accessToken``：
先 ``POST /nacos/v1/auth/login`` 用账号密码换令牌（默认有效 5 小时），之后作为查询参数附带。
没有配置账号（``NACOS_USERNAME`` 为空）时完全不参与，请求与以前一样。

注册发现（异步，``token``）与启动时读配置（同步，``token_sync``）共用这一个实现。
"""
from __future__ import annotations

import time
from typing import Callable

import httpx

#: 提前换令牌的比例：有效期过去 80% 就重新登录，避开"刚好在请求途中过期"
_REFRESH_RATIO = 0.8
#: Nacos 默认的令牌有效期（秒），登录响应里没有 tokenTtl 时使用
_DEFAULT_TTL_SECONDS = 18000


class NacosAuthError(httpx.HTTPError):
    """登录失败（账号密码错误、Nacos 不可达、响应里没有令牌）。继承 httpx.HTTPError，调用方按网络错误统一处理。"""


class NacosAuth:
    """账号密码换 accessToken，进程内缓存。"""

    def __init__(self, server_addr: str, username: str, password: str,
                 clock: Callable[[], float] = time.monotonic):
        self._url = f"http://{server_addr.strip().rstrip('/')}/nacos/v1/auth/login"
        self._username = username.strip()
        self._password = password
        self._clock = clock
        self._token: str | None = None
        self._expires_at = 0.0

    @property
    def enabled(self) -> bool:
        """配置了账号才启用鉴权。"""
        return bool(self._username)

    def _cached(self) -> str | None:
        if self._token and self._clock() < self._expires_at:
            return self._token
        return None

    async def token(self, client: httpx.AsyncClient) -> str | None:
        """当前可用的令牌；未启用鉴权返回 None。过期或失效后重新登录。

        Raises:
            NacosAuthError: 登录失败。
        """
        if not self.enabled:
            return None
        cached = self._cached()
        if cached:
            return cached
        try:
            response = await client.post(self._url, data={"username": self._username, "password": self._password})
        except httpx.HTTPError as exc:
            raise NacosAuthError(f"nacos login failed: {exc}") from exc
        return self._accept(response)

    def token_sync(self, timeout: float = 5.0) -> str | None:
        """同步版本，启动时读配置用（那时还没有事件循环）。"""
        if not self.enabled:
            return None
        cached = self._cached()
        if cached:
            return cached
        try:
            response = httpx.post(self._url, data={"username": self._username, "password": self._password},
                                  timeout=timeout)
        except httpx.HTTPError as exc:
            raise NacosAuthError(f"nacos login failed: {exc}") from exc
        return self._accept(response)

    def invalidate(self) -> None:
        """令牌被 Nacos 拒绝（403）时调用，下一次请求重新登录。"""
        self._token = None
        self._expires_at = 0.0

    def _accept(self, response: httpx.Response) -> str:
        if response.status_code != 200:
            raise NacosAuthError(f"nacos login failed: HTTP {response.status_code}，检查 NACOS_USERNAME / NACOS_PASSWORD")
        try:
            data = response.json()
        except ValueError as exc:
            raise NacosAuthError("nacos login response is not JSON") from exc
        token = data.get("accessToken") if isinstance(data, dict) else None
        if not token:
            raise NacosAuthError("nacos login response has no accessToken")
        ttl = float(data.get("tokenTtl") or _DEFAULT_TTL_SECONDS)
        self._token = token
        self._expires_at = self._clock() + ttl * _REFRESH_RATIO
        return token
