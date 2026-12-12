"""按企业的 Agent 运行配置。

链路位置：企业管理员在控制台「Agent 配置」保存 -> Java 运营服务写 MySQL ``agent_config``（每家企业一套版本）
-> 本服务在企业的请求到来时经 ``GET /internal/agent-config/{tenantId}`` 拉取 -> ``TenantConfigStore`` 缓存。

每个入口（问答、MCP、文档解析、重新切片）在开始处理前调用 ``activate(tenant_id)``，把这家企业的配置放进
contextvar；之后同一个 asyncio 任务里的模型调用（``ProviderResolver.current``）、向量化、Agent 参数都读这一份，
不同企业的并发请求互不串用。

为什么是拉取而不是推送：按企业拆分后，推送要"实例数 × 企业数"，新扩容的实例还得补推所有企业；
拉取让每个实例只持有正在使用的企业的配置。运营服务保存后会调 ``/v1/config/invalidate`` 让各实例立即丢弃缓存，
通知没送到的实例最迟在 ``agent_config_ttl_seconds`` 后拿到新配置。
"""
from __future__ import annotations

import asyncio
import contextvars
import logging
import time
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Callable

from app.services.prompts import DEFAULT_SYSTEM_PROMPT
from app.services.tools import TOOL_REGISTRY

if TYPE_CHECKING:
    from app.services.java_client import JavaClient

logger = logging.getLogger(__name__)

#: 拉取失败、手里也没有旧配置时，默认配置的缓存时间：既不每次请求都去敲运营服务，恢复后也能很快拿到真配置。
_FAILURE_TTL_SECONDS = 5.0


@dataclass(frozen=True)
class AgentRuntimeConfig:
    """一家企业的运行参数，字段与 MySQL ``agent_config`` 表同名列一一对应。Python 只读，MySQL 是事实来源。

    Attributes:
        tenant_id: 所属企业；为空表示没有企业上下文时使用的内置默认值。
        version: 企业内的配置版本。0 表示企业还没有保存过，正在使用内置默认值。
        system_prompt: 系统提示词。
        model: 对话模型名。``offline-default`` 是占位值，表示还没有填写（离线模式）。
        temperature: 采样温度，0~2，只用于最终回答；规划固定用 0。
        top_p: nucleus sampling 阈值，0~1。
        max_steps: 单轮最多工具调用次数，存储时被夹到 1~10。
        top_k: 检索召回条数，存储时被夹到 1~20。
        enabled_tools: 允许使用的工具名；不在 ``SUPPORTED_TOOLS`` 中的名称会在运行时被忽略。
        llm_base_url: 企业接入的模型接口地址（可以是中转站）；空串表示未接入。
        llm_api_key: API 密钥**密文**，由 ``provider.ProviderResolver`` 在调用前解密；空串表示未接入。
        embedding_model: 向量模型；空串表示使用内置离线向量。
        llm_wire_api: 对话接口协议，``chat``（Chat Completions）或 ``responses``。
        embedding_base_url: 向量接口地址；空串表示和对话用同一个服务。
        embedding_api_key: 向量接口密钥**密文**；单独填写了向量地址时才用，可以为空（如本机 Ollama）。
    """

    tenant_id: str | None = None
    version: int = 0
    system_prompt: str = DEFAULT_SYSTEM_PROMPT
    model: str = "offline-default"
    temperature: float = 0.3
    top_p: float = 0.9
    max_steps: int = 4
    top_k: int = 6
    # 默认启用注册表中的全部工具：与 Java 侧内置默认配置一致
    enabled_tools: tuple[str, ...] = field(default_factory=lambda: tuple(TOOL_REGISTRY))
    llm_base_url: str = ""
    llm_api_key: str = ""
    embedding_model: str = ""
    llm_wire_api: str = "chat"
    embedding_base_url: str = ""
    embedding_api_key: str = ""

    @classmethod
    def from_payload(cls, payload: dict, tenant_id: str | None) -> "AgentRuntimeConfig":
        """把运营服务返回的 camelCase JSON 转成配置；缺失或为空的项用默认值，数值夹到合法范围。"""
        default = cls(tenant_id=tenant_id)
        return cls(
            tenant_id=tenant_id,
            version=int(payload.get("version") or 0),
            system_prompt=str(payload.get("systemPrompt") or default.system_prompt),
            model=str(payload.get("model") or default.model),
            temperature=float(payload.get("temperature", default.temperature)),
            top_p=float(payload.get("topP", default.top_p)),
            max_steps=max(1, min(10, int(payload.get("maxSteps", default.max_steps)))),
            top_k=max(1, min(20, int(payload.get("topK", default.top_k)))),
            enabled_tools=tuple(payload.get("enabledTools") or default.enabled_tools),
            llm_base_url=str(payload.get("llmBaseUrl") or ""),
            llm_api_key=str(payload.get("llmApiKey") or ""),
            embedding_model=str(payload.get("embeddingModel") or ""),
            llm_wire_api=str(payload.get("llmWireApi") or "chat"),
            embedding_base_url=str(payload.get("embeddingBaseUrl") or ""),
            embedding_api_key=str(payload.get("embeddingApiKey") or ""),
        )


#: 当前任务正在服务的企业配置。没有激活过（例如单测、命令行工具）时是内置默认值：离线模式。
_current: contextvars.ContextVar[AgentRuntimeConfig | None] = contextvars.ContextVar("agent_config", default=None)
_DEFAULT = AgentRuntimeConfig()


def current_config() -> AgentRuntimeConfig:
    """当前任务的企业配置；没有激活时返回内置默认值（离线模式）。"""
    return _current.get() or _DEFAULT


def use_config(config: AgentRuntimeConfig) -> None:
    """把配置放进当前任务的上下文。``activate`` 内部使用；单测与连通性测试也直接调用。"""
    _current.set(config)


@dataclass
class _Entry:
    config: AgentRuntimeConfig
    expires_at: float


class TenantConfigStore:
    """企业配置缓存：命中且未过期直接用；过期或未命中时向运营服务拉取，同一企业的并发请求只拉一次。

    拉取失败时沿用手里的旧配置（再缓存一小段时间后重试）；从来没拉到过就用内置默认值（离线模式），
    问答仍然可用，只是暂时不调用企业的模型服务。

    协作对象：入口（``api/agent.py``、MCP、解析 worker、重新切片）调用 ``activate``；
    ``/v1/config/invalidate`` 调用 ``invalidate``；``AgentService`` 与 ``ProviderResolver`` 读 ``current_config``。
    """

    def __init__(self, java: "JavaClient | None", ttl_seconds: float = 30.0,
                 clock: Callable[[], float] = time.monotonic):
        self._java = java
        self._ttl = ttl_seconds
        self._clock = clock
        self._entries: dict[str, _Entry] = {}
        # 正在进行的拉取：同一企业的并发未命中共享一次请求，不会在缓存过期的那一刻一起打到运营服务
        self._inflight: dict[str, asyncio.Future] = {}

    async def activate(self, tenant_id: str | None) -> AgentRuntimeConfig:
        """取企业配置并放进当前任务的上下文，返回该配置。没有企业（系统任务）时激活内置默认值。"""
        config = await self.get(tenant_id) if tenant_id else AgentRuntimeConfig()
        use_config(config)
        return config

    async def get(self, tenant_id: str) -> AgentRuntimeConfig:
        """取企业配置（带缓存）。"""
        entry = self._entries.get(tenant_id)
        if entry is not None and entry.expires_at > self._clock():
            return entry.config
        pending = self._inflight.get(tenant_id)
        if pending is None:
            pending = asyncio.ensure_future(self._load(tenant_id))
            self._inflight[tenant_id] = pending
            pending.add_done_callback(lambda _: self._inflight.pop(tenant_id, None))
        # shield：某个等待者被取消（例如问答被用户中断）不影响其他等待者拿到结果
        return await asyncio.shield(pending)

    def invalidate(self, tenant_id: str) -> bool:
        """丢弃企业的缓存，下一次请求重新拉取。返回是否确实有缓存被丢弃。"""
        return self._entries.pop(tenant_id, None) is not None

    def cached(self, tenant_id: str) -> AgentRuntimeConfig | None:
        """只看缓存、不拉取（调试接口用）。"""
        entry = self._entries.get(tenant_id)
        return None if entry is None else entry.config

    @property
    def cached_tenants(self) -> int:
        return len(self._entries)

    async def _load(self, tenant_id: str) -> AgentRuntimeConfig:
        previous = self._entries.get(tenant_id)
        try:
            if self._java is None:
                raise RuntimeError("没有运营服务客户端")
            payload = await self._java.agent_config(tenant_id)
            config = AgentRuntimeConfig.from_payload(payload, tenant_id)
            ttl = self._ttl
        except Exception as exc:  # noqa: BLE001 - 任何失败都降级，不能让问答因为拿不到配置而失败
            config = previous.config if previous is not None else AgentRuntimeConfig(tenant_id=tenant_id)
            ttl = _FAILURE_TTL_SECONDS
            logger.warning("load agent config of tenant %s failed, using %s: %s", tenant_id,
                           "last known version %s" % config.version if previous else "offline defaults", exc)
        self._entries[tenant_id] = _Entry(config, self._clock() + ttl)
        return config
