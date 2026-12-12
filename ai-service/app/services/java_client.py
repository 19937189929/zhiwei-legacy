"""Java 内部接口客户端。

本服务对 Java 的全部调用都经过这里，统一附带内部令牌与 requestId，统一把 HTTP 错误与业务错误转成
``JavaServiceError``。Java 侧对应 ``InternalKnowledgeController``（知识服务）、
``InternalChatController``（对话服务）与用户服务的内部接口。

服务地址：启用 Nacos 时每次请求前经 ``NacosDiscovery.resolve`` 按服务名解析（多实例轮询），
未启用或 Nacos 不可用时使用配置中的静态地址。

熔断：每个目标服务一个 ``CircuitBreaker``。某个 Java 服务挂掉时，后续请求直接失败而不是
每次都等满超时，Agent 工具能立刻降级，用户不会对着空白等待。
"""
from __future__ import annotations

import logging
import time
from typing import TYPE_CHECKING, Callable
from urllib.parse import quote

import httpx

from app.core.config import Settings
from app.core.identity import identity_headers
from app.core.logging import current_request_id
from app.services.discovery import ADMIN_SERVICE, CHAT_SERVICE, KNOWLEDGE_SERVICE, USER_SERVICE

if TYPE_CHECKING:
    from app.services.discovery import NacosDiscovery

logger = logging.getLogger(__name__)


class JavaServiceError(RuntimeError):
    """调用 Java 失败：网络不可达、非 2xx 响应、响应不是合法 JSON、业务码 ``code`` 非 0，或熔断中。"""


class _DownstreamFailure(JavaServiceError):
    """计入熔断的失败：网络错误、超时或 5xx，说明下游服务本身不健康。

    4xx 与业务错误码不计入：那是请求本身的问题（参数错、无权限、数据不存在），服务是活的，
    如果也算失败，一个用户反复查不存在的文档就能把整个服务熔断掉。
    """


class _ClientError(JavaServiceError):
    """4xx：请求本身有问题，下游服务是健康的，不计入熔断。"""


class CircuitBreaker:
    """单个下游服务的熔断器：CLOSED -> OPEN -> HALF_OPEN -> CLOSED。

    - CLOSED：正常放行，连续失败达到 ``failure_threshold`` 次转 OPEN；任一次成功清零计数；
    - OPEN：直接拒绝，``recovery_seconds`` 秒后转 HALF_OPEN；
    - HALF_OPEN：只放行 1 个探测请求，成功则回到 CLOSED，失败则重新 OPEN 并重新计时；
      探测进行中的其他请求一律拒绝，避免服务刚恢复就被积压的请求再次打垮。

    纯 asyncio 实现：所有状态迁移都在同一事件循环里、没有 await 穿插，不需要锁。
    调用方必须保证每次 ``before_call`` 成功后恰好调用一次 ``on_success`` 或 ``on_failure``。
    """

    CLOSED = "CLOSED"
    OPEN = "OPEN"
    HALF_OPEN = "HALF_OPEN"

    def __init__(self, name: str, failure_threshold: int = 5, recovery_seconds: float = 30.0,
                 clock: Callable[[], float] = time.monotonic):
        self.name = name
        self._threshold = failure_threshold
        self._recovery = recovery_seconds
        self._clock = clock
        self._state = self.CLOSED
        self._failures = 0
        self._opened_at = 0.0
        self._probing = False

    @property
    def state(self) -> str:
        """当前状态；OPEN 且冷却期已过时报告为 HALF_OPEN（真正迁移发生在下一次 ``before_call``）。"""
        if self._state == self.OPEN and self._clock() - self._opened_at >= self._recovery:
            return self.HALF_OPEN
        return self._state

    def before_call(self) -> None:
        """请求发出前调用：放行则返回，否则抛出熔断异常。

        Raises:
            JavaServiceError: 熔断中，或半开状态下已有探测请求在途。
        """
        if self._state == self.OPEN:
            remaining = self._recovery - (self._clock() - self._opened_at)
            if remaining > 0:
                raise JavaServiceError(f"{self.name} 服务熔断中，约 {int(remaining) + 1} 秒后重试")
            self._state = self.HALF_OPEN
            self._probing = False
        if self._state == self.HALF_OPEN:
            if self._probing:
                raise JavaServiceError(f"{self.name} 服务熔断中，正在探测恢复")
            self._probing = True

    def on_success(self) -> None:
        """请求成功（含 4xx / 业务错误）：清零失败计数，半开探测成功则恢复 CLOSED。"""
        if self._state != self.CLOSED:
            logger.info("circuit %s closed", self.name)
        self._state = self.CLOSED
        self._failures = 0
        self._probing = False

    def on_failure(self) -> None:
        """请求失败：半开探测失败立即重新熔断；关闭状态累计到阈值后熔断。"""
        self._probing = False
        if self._state == self.HALF_OPEN:
            self._trip()
            return
        self._failures += 1
        if self._state == self.CLOSED and self._failures >= self._threshold:
            self._trip()

    def _trip(self) -> None:
        self._state = self.OPEN
        self._opened_at = self._clock()
        logger.warning("circuit %s opened after %s consecutive failures", self.name, self._failures)


class JavaClient:
    """调用 Java 内部接口。

    知识服务：拉原文件、上报解析开始、回传解析结果、检索文档、列知识库与文档状态；
    对话服务：查用户用量、最近会话；
    用户服务：查额度、未读通知、登录记录。
    所有请求携带 X-Internal-Token；Java 侧 InternalAuthFilter 会统一校验。

    内部持有一个长连接的 ``httpx.AsyncClient``（不设 base_url，实例地址可能每次不同），
    应用关闭时需调用 ``close()``。
    """

    def __init__(self, settings: Settings, discovery: "NacosDiscovery | None" = None,
                 clock: Callable[[], float] = time.monotonic):
        self._settings = settings
        self._discovery = discovery
        self._static = {
            KNOWLEDGE_SERVICE: settings.java_knowledge_url.rstrip("/"),
            CHAT_SERVICE: settings.java_chat_url.rstrip("/"),
            USER_SERVICE: settings.java_user_url.rstrip("/"),
            ADMIN_SERVICE: settings.java_admin_url.rstrip("/"),
        }
        # 按服务而不是按实例熔断：Nacos 已负责剔除不健康实例，这里兜的是"整个服务不可用"
        self._breakers = {name: CircuitBreaker(name, clock=clock) for name in self._static}
        self._client = httpx.AsyncClient(timeout=settings.java_timeout_seconds)

    async def close(self) -> None:
        """关闭底层连接池。"""
        await self._client.aclose()

    def breaker(self, service: str) -> CircuitBreaker:
        """取某个服务的熔断器，供测试与排查使用。"""
        return self._breakers[service]

    def _headers(self) -> dict[str, str]:
        """每次请求时现取 requestId 与身份（用户、租户），保证同一个客户端实例在不同请求/消息间不串号。

        身份头让 Java 侧把查询限定在当前用户的租户内，并按他的授权快照判断共享知识库是否可读。
        """
        return {
            "X-Internal-Token": self._settings.internal_token,
            "X-Request-Id": current_request_id(),
            **identity_headers(),
        }

    async def _base_url(self, service: str) -> str:
        """解析服务根地址：启用 Nacos 时走发现（内部已含静态兜底），否则直接用静态地址。"""
        if self._discovery is not None and self._discovery.enabled:
            return (await self._discovery.resolve(service, self._static[service])).rstrip("/")
        return self._static[service]

    # ------------------------------------------------------------------ 知识服务

    async def download_document(self, document_id: str) -> bytes:
        """GET 知识服务 ``/internal/knowledge/documents/{id}/content``，返回原始文件字节（整篇读入内存）。"""
        data, _ = await self.download_original(document_id)
        return data

    async def download_original(self, document_id: str) -> tuple[bytes, str]:
        """同 ``download_document``，另外返回响应头 ``X-File-Password``：加密 PDF 打开密码的**密文**（没有时为空串），
        由调用方在内存里解密。"""
        response = await self._request(
            KNOWLEDGE_SERVICE, "GET", f"/internal/knowledge/documents/{_seg(document_id)}/content")
        return response.content, response.headers.get("X-File-Password", "")

    async def report_progress(self, document_id: str, stage: str, percent: int, detail: str) -> None:
        """POST 知识服务 ``/internal/knowledge/documents/{id}/progress``：解析进度，只用于列表上的进度条。"""
        await self._call_json(KNOWLEDGE_SERVICE, "POST", f"/internal/knowledge/documents/{_seg(document_id)}/progress",
                              json={"stage": stage, "percent": max(0, min(100, percent)), "detail": detail[:120]})

    async def live_documents(self, document_ids: list[str]) -> set[str]:
        """POST 知识服务 ``/internal/knowledge/documents/live``：给定 ID 中仍在用（未删除、未被取代）的文档。"""
        data = await self._call_json(KNOWLEDGE_SERVICE, "POST", "/internal/knowledge/documents/live",
                                     json={"documentIds": document_ids})
        return {str(d) for d in (data or [])}

    async def report_processing(self, document_id: str) -> None:
        """POST 知识服务 ``/internal/knowledge/documents/{id}/processing``，告知 Java 已开始解析。

        Java 只在文档仍为 PENDING 时把它改成 PROCESSING，重复上报没有副作用。

        Raises:
            JavaServiceError: 调用失败。
        """
        await self._call_json(
            KNOWLEDGE_SERVICE, "POST", f"/internal/knowledge/documents/{_seg(document_id)}/processing")

    async def report_ingest(self, document_id: str, *, status: str, chunk_count: int = 0,
                            char_count: int = 0, full_text: str = "",
                            error_message: str | None = None, tokens_used: int = 0,
                            retryable: bool = True) -> None:
        """POST 知识服务 ``/internal/knowledge/documents/{id}/ingest-result``，请求体对应 Java ``IngestResultRequest``。

        Args:
            status: ``READY`` 或 ``FAILED``。
            chunk_count: 切块数，写入 ``kb_document.chunk_count``。
            char_count: 全文字数。Java 实际以收到的 ``fullText`` 长度写入 ``kb_document.char_count``。
            full_text: 抽取出的全文，Java 落盘并写入 Elasticsearch 供关键词搜索；失败时为空串。
            error_message: 失败原因，写入 ``kb_document.error_message``；成功时为 None。
            tokens_used: 解析阶段的估算 token 数。
            retryable: 失败能否靠自动重试解决；文件本身的问题（没有文字、需要密码）传 False，Java 直接置为失败。

        Raises:
            JavaServiceError: 调用失败。
        """
        await self._call_json(
            KNOWLEDGE_SERVICE, "POST",
            f"/internal/knowledge/documents/{_seg(document_id)}/ingest-result",
            json={
                "status": status,
                "chunkCount": chunk_count,
                "charCount": char_count,
                "fullText": full_text,
                "errorMessage": error_message,
                "tokensUsed": tokens_used,
                "retryable": retryable,
            },
        )

    async def search_documents(self, keyword: str, knowledge_base_id: str | None, limit: int = 5,
                               owner_id: str | None = None) -> list[dict]:
        """POST 知识服务 ``/internal/knowledge/search``，按关键词查文档，返回 Java ``DocumentHitDto`` 列表。

        knowledge_base_id 为 None 时 Java 不按知识库过滤；owner_id 为当前用户时 Java 只返回其本人的文档，
        这是 document_lookup 工具"只能查自己的文档"的数据边界。

        Raises:
            JavaServiceError: 调用失败。
        """
        data = await self._call_json(
            KNOWLEDGE_SERVICE, "POST", "/internal/knowledge/search",
            json={"keyword": keyword, "knowledgeBaseId": knowledge_base_id, "limit": limit,
                  "ownerId": owner_id},
        )
        return data or []

    async def list_knowledge_bases(self, user_id: str) -> list[dict]:
        """GET 知识服务 ``/internal/knowledge/users/{userId}/bases``。

        Returns:
            ``[{id, name, documentCount, readyDocuments}]``。
        """
        data = await self._call_json(
            KNOWLEDGE_SERVICE, "GET", f"/internal/knowledge/users/{_seg(user_id)}/bases")
        return data or []

    async def list_documents(self, user_id: str, status: str | None = None, keyword: str | None = None,
                             limit: int = 10) -> list[dict]:
        """GET 知识服务 ``/internal/knowledge/users/{userId}/documents?status=&keyword=&limit=``。

        Args:
            status: ``FAILED`` / ``PENDING`` / ``PROCESSING`` / ``READY``，None 表示不过滤（不传该参数）。
            keyword: 标题关键词，None 或空串不传。

        Returns:
            ``[{id, title, knowledgeBaseName, status, errorMessage, chunkCount, citeCount, negCount, createdAt}]``。
        """
        params: dict[str, str | int] = {"limit": limit}
        if status:
            params["status"] = status
        if keyword:
            params["keyword"] = keyword
        data = await self._call_json(
            KNOWLEDGE_SERVICE, "GET", f"/internal/knowledge/users/{_seg(user_id)}/documents", params=params)
        return data or []

    # ------------------------------------------------------------------ 对话服务

    async def user_usage(self, user_id: str, days: int = 7) -> dict:
        """GET 对话服务 ``/internal/chat/usage/{userId}?days=N``，返回 Java ``UserUsageDto``。

        字段：messages 对话轮数、tokensIn / tokensOut 输入输出 token、quotaLimit / quotaUsed 本月额度、
        recent 每日明细 ``[{date, messages, tokens}]``。

        Raises:
            JavaServiceError: 调用失败。
        """
        data = await self._call_json(
            CHAT_SERVICE, "GET", f"/internal/chat/usage/{_seg(user_id)}", params={"days": days})
        return data or {}

    async def recent_conversations(self, user_id: str, limit: int = 5) -> list[dict]:
        """GET 对话服务 ``/internal/chat/users/{userId}/conversations?limit=N``。

        Returns:
            ``[{id, title, kbId, mode, messageCount, lastMessageAt, archived}]``。
        """
        data = await self._call_json(
            CHAT_SERVICE, "GET", f"/internal/chat/users/{_seg(user_id)}/conversations", params={"limit": limit})
        return data or []

    # ------------------------------------------------------------------ 用户服务

    async def user_quota(self, user_id: str) -> dict:
        """GET 用户服务 ``/internal/users/quota/{userId}``。

        Returns:
            ``{userId, period, monthlyLimit, usedTokens, storageLimitBytes, usedStorageBytes}``。
        """
        data = await self._call_json(USER_SERVICE, "GET", f"/internal/users/quota/{_seg(user_id)}")
        return data or {}

    async def unread_notifications(self, user_id: str, limit: int = 5) -> dict:
        """GET 用户服务 ``/internal/users/{userId}/notifications/unread?limit=N``。

        Returns:
            ``{unread: int, items: [{id, type, title, content, createdAt}]}``。
        """
        data = await self._call_json(
            USER_SERVICE, "GET", f"/internal/users/{_seg(user_id)}/notifications/unread", params={"limit": limit})
        return data or {}

    async def login_history(self, user_id: str, limit: int = 5) -> list[dict]:
        """GET 用户服务 ``/internal/users/{userId}/login-history?limit=N``。

        Returns:
            ``[{id, success, reason, ip, createdAt}]``，按时间倒序。
        """
        data = await self._call_json(
            USER_SERVICE, "GET", f"/internal/users/{_seg(user_id)}/login-history", params={"limit": limit})
        return data or []

    async def verify_api_token(self, token: str) -> dict:
        """POST 用户服务 ``/internal/users/api-tokens/verify``，用个人访问令牌换出用户身份（MCP 接入）。

        令牌放在请求体里，不进 URL 与访问日志。

        Returns:
            ``{userId, tenantId, username, displayName}``。

        Raises:
            JavaServiceError: 令牌无效、账号停用、企业停用 / 到期，或用户服务不可用。
        """
        data = await self._call_json(USER_SERVICE, "POST", "/internal/users/api-tokens/verify",
                                     json={"token": token})
        return data or {}

    async def ready_documents(self, page: int, size: int = 100, knowledge_base_id: str | None = None) -> dict:
        """GET 知识服务 ``/internal/knowledge/documents?status=READY``：全平台可检索文档的分页列表（系统上下文，不限租户）。

        Returns:
            ``{records: [DocumentSummaryDto], total, page, size}``；size 最大 100（分页插件的上限）。
        """
        params: dict[str, str | int] = {"page": page, "size": size, "status": "READY"}
        if knowledge_base_id:
            params["kbId"] = knowledge_base_id
        data = await self._call_json(KNOWLEDGE_SERVICE, "GET", "/internal/knowledge/documents", params=params)
        return data or {}

    async def agent_config(self, tenant_id: str) -> dict:
        """GET 运营服务 ``/internal/agent-config/{tenantId}``：企业的 Agent 运行配置。

        Returns:
            ``AgentRuntimeConfig``（camelCase）：版本、提示词、模型、采样参数、工具，以及企业接入的模型服务
            （``llmApiKey`` 是密文）。企业还没有保存过配置时是内置默认值（离线模式）。
        """
        return await self._call_json(ADMIN_SERVICE, "GET", f"/internal/agent-config/{_seg(tenant_id)}") or {}

    async def update_chunk_count(self, document_id: str, chunk_count: int, full_text: str | None = None) -> None:
        """POST 知识服务 ``/internal/knowledge/documents/{id}/chunk-count``：重新切片后同步片段数。

        带上 ``full_text`` 时 Java 一并重写落盘全文和 ES 索引（PDF 清洗掉页眉页脚后，全文检索也要换成干净的全文）。
        """
        payload: dict = {"chunkCount": chunk_count}
        if full_text:
            payload["fullText"] = full_text
        await self._call_json(KNOWLEDGE_SERVICE, "POST", f"/internal/knowledge/documents/{_seg(document_id)}/chunk-count",
                              json=payload)

    async def restricted_documents(self, knowledge_base_id: str, user_id: str) -> dict:
        """GET 知识服务 ``/internal/knowledge/bases/{id}/restricted-documents?userId=``。

        用户读不了这个知识库时 Java 返回 403（抛 ``JavaServiceError``）；能读时返回
        ``{excluded, confidential}``：检索必须排除 excluded，与网页端问答前的检查是同一个接口。
        """
        data = await self._call_json(
            KNOWLEDGE_SERVICE, "GET", f"/internal/knowledge/bases/{_seg(knowledge_base_id)}/restricted-documents",
            params={"userId": user_id})
        return data or {}

    async def search_scope(self, user_id: str) -> dict:
        """GET 知识服务 ``/internal/knowledge/search-scope?userId=``：可读的全部知识库及其中要排除的文档。

        返回 ``{knowledgeBaseIds, excluded, confidential}``，与网页端没有绑定知识库的会话问答前的检查是同一个接口。
        """
        data = await self._call_json(KNOWLEDGE_SERVICE, "GET", "/internal/knowledge/search-scope",
                                     params={"userId": user_id})
        return data or {}

    # ------------------------------------------------------------------ 底层

    async def _call_json(self, service: str, method: str, path: str, **kwargs):
        """发送请求，解析 JSON 并拆出 Java ``ApiResult`` 的 data。"""
        response = await self._request(service, method, path, **kwargs)
        try:
            payload = response.json()
        except ValueError as exc:
            raise JavaServiceError(f"Java 服务返回了非 JSON 响应: {response.text[:300]}") from exc
        return self._unwrap(payload)

    async def _request(self, service: str, method: str, path: str, **kwargs) -> httpx.Response:
        """经熔断器发送请求并检查 HTTP 状态码。

        取消（工具层 ``asyncio.wait_for`` 超时）也计为失败：下游慢到触发超时正是熔断要识别的信号；
        同时保证半开探测被取消时不会一直占着探测名额。

        Raises:
            JavaServiceError: 熔断中、非 2xx（附带前 300 字响应体便于排查）或网络错误。
        """
        breaker = self._breakers[service]
        breaker.before_call()
        try:
            response = await self._send(service, method, path, **kwargs)
        except _ClientError:
            # 4xx：服务能正常应答，对熔断器而言是一次成功
            breaker.on_success()
            raise
        except BaseException:
            # 网络错误、5xx、取消与意外异常都计为失败
            breaker.on_failure()
            raise
        breaker.on_success()
        return response

    async def _send(self, service: str, method: str, path: str, **kwargs) -> httpx.Response:
        """实际发出 HTTP 请求；4xx 以普通 ``JavaServiceError`` 返回给熔断器视为"服务存活"。"""
        url = await self._base_url(service) + path
        try:
            response = await self._client.request(method, url, headers=self._headers(), **kwargs)
        except httpx.HTTPError as exc:
            raise _DownstreamFailure(f"Java 服务不可达: {exc}") from exc
        if response.status_code >= 500:
            raise _DownstreamFailure(f"Java 服务返回 {response.status_code}: {response.text[:300]}")
        if response.status_code >= 400:
            raise _ClientError(f"Java 服务返回 {response.status_code}: {response.text[:300]}")
        return response

    @staticmethod
    def _unwrap(payload):
        """拆 Java ``ApiResult``：``{"code": 0, "message": "...", "data": ...}``，返回 data。

        Raises:
            JavaServiceError: 响应不是 ApiResult 结构，或业务码非 0。
        """
        if not isinstance(payload, dict) or "code" not in payload:
            raise JavaServiceError("Java 服务响应格式不正确")
        if payload.get("code") != 0:
            raise JavaServiceError(payload.get("message") or "Java 服务业务错误")
        return payload.get("data")


def _seg(value) -> str:
    """路径参数转义：ID 本应是数字串，转义是为了防止异常值（含 ``/`` 或 ``..``）改写请求路径。"""
    return quote(str(value), safe="")
