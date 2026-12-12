"""MCP Server：把知微的知识库工具开放给外部 AI 助手（Claude Desktop、Cursor、Cherry Studio 等）。

链路位置：MCP 客户端 -> Nginx ``/mcp`` -> 本服务 ``/mcp``（Streamable HTTP，无状态 JSON 响应）。
不经过网关：网关只认 30 分钟有效的 JWT，MCP 客户端用的是长期有效的个人访问令牌，由这里转给账号服务校验。

身份与权限（与网页端问答走同一套规则，不另开后门）：
1. 每个请求读 ``Authorization: Bearer zw_pat_...``，经账号服务换成 (用户, 租户)，校验结果缓存 60 秒；
   账号停用、企业到期、令牌被删除 / 吊销后，最迟 60 秒失效；
2. 换出的身份写进 ``app.core.identity``，之后工具回调 Java 内部接口都带着这个用户的 X-User-Id / X-Tenant-Id，
   租户 SQL 改写、知识库可见性、数据范围全部照常生效；
3. 检索类工具额外调一次 ``restricted-documents``（指定了知识库）或 ``search-scope``（没有指定，检索可读的全部
   知识库）：读不了的知识库直接拒绝，密级高于他的文档从检索里排除。

工具来自 ``app.services.tools.TOOL_REGISTRY``——Agent 内部用的同一张表，新增工具两边同时可用。
检索类工具有一个可选的 ``knowledge_base_id`` 参数（网页端由会话绑定）：指定了只查那个库，
不指定查可读的全部知识库；``list_knowledge_bases`` 列出可用的知识库。
"""
from __future__ import annotations

import logging
import time
from contextlib import asynccontextmanager

import mcp.types as types
from mcp.server.lowlevel import Server
from mcp.server.streamable_http_manager import StreamableHTTPSessionManager
from mcp.server.transport_security import TransportSecuritySettings
from starlette.responses import JSONResponse
from starlette.types import Receive, Scope, Send

from app.core.identity import set_identity
from app.core.metrics import MCP_REQUESTS
from app.services.java_client import JavaClient, JavaServiceError
from app.services.runtime_config import TenantConfigStore
from app.services.tools import TOOL_REGISTRY, ToolExecutor, ToolSpec

logger = logging.getLogger(__name__)

#: 令牌校验结果的缓存时间（秒）。MCP 客户端一次对话会连续调好几个工具，每次都查库没有必要。
_VERIFY_TTL = 60.0
#: 缓存上限，超出时整体清空（个人令牌数量很少，不需要 LRU）。
_VERIFY_MAX = 2048
#: 检索类工具的知识库参数：网页端由会话绑定，MCP 里由调用方指定，不指定检索可读的全部知识库。
_KB_PARAM = {"knowledge_base_id": {
    "type": "string",
    "description": "只检索这个知识库（ID 用 list_knowledge_bases 查看）；不填检索你可读的全部知识库",
}}
#: 工具结果正文里每个切块的最大字符数，避免一次返回把客户端的上下文塞满。
_CHUNK_CHARS = 600


class McpAuthError(Exception):
    """令牌缺失或无效，返回 401。"""


class TokenVerifier:
    """个人访问令牌 -> 身份，带 60 秒缓存。只缓存成功结果：失败（含账号停用）每次都重新问账号服务。"""

    def __init__(self, java: JavaClient, clock=time.monotonic):
        self._java = java
        self._clock = clock
        self._cache: dict[str, tuple[float, dict]] = {}

    async def verify(self, token: str) -> dict:
        now = self._clock()
        cached = self._cache.get(token)
        if cached and cached[0] > now:
            return cached[1]
        try:
            identity = await self._java.verify_api_token(token)
        except JavaServiceError as exc:
            self._cache.pop(token, None)
            raise McpAuthError(str(exc)) from exc
        if not identity.get("userId") or not identity.get("tenantId"):
            raise McpAuthError("访问令牌无效")
        if len(self._cache) >= _VERIFY_MAX:
            self._cache.clear()
        self._cache[token] = (now + _VERIFY_TTL, identity)
        return identity


def tool_definitions() -> list[types.Tool]:
    """把注册表里的工具转换成 MCP 工具声明；检索类工具追加可选的 knowledge_base_id。"""
    tools = []
    for spec in TOOL_REGISTRY.values():
        schema = {**spec.parameters, "properties": dict(spec.parameters.get("properties", {}))}
        if spec.retrieves:
            schema["properties"].update(_KB_PARAM)
        tools.append(types.Tool(
            name=spec.name,
            title=spec.label,
            description=spec.description,
            input_schema=schema,
            # 全部工具都是只读查询：客户端据此可以不弹"是否允许执行"的确认
            annotations=types.ToolAnnotations(title=spec.label, read_only_hint=True, destructive_hint=False,
                                              idempotent_hint=True, open_world_hint=False),
        ))
    return tools


class McpService:
    """MCP 端点：鉴权 + 工具执行。作为 ASGI 应用挂在 FastAPI 的 ``/mcp`` 上。"""

    def __init__(self, executor: ToolExecutor, java: JavaClient, top_k: int = 6,
                 configs: TenantConfigStore | None = None):
        self._executor = executor
        self._java = java
        self._top_k = top_k
        # 检索时把问题向量化要用令牌所属企业的向量模型，和网页端问答一致
        self._configs = configs
        self._verifier = TokenVerifier(java)
        self._tools = tool_definitions()
        self._server = Server("zhiwei-knowledge", version="1.0.0",
                              instructions="知微企业知识库：先用 list_knowledge_bases 查看可用的知识库，"
                                           "再用 knowledge_search 在指定知识库里检索，回答时注明出处文档。",
                              on_list_tools=self._list_tools, on_call_tool=self._call_tool)
        self._manager: StreamableHTTPSessionManager | None = None

    @asynccontextmanager
    async def run(self):
        """随 FastAPI 生命周期启停。无状态模式：每个请求独立，不保存会话，多实例部署不需要粘性路由。"""
        # DNS 重绑定防护针对的是"浏览器访问本机服务"；这里在 Nginx 后面、靠令牌鉴权，关闭 Host 白名单校验
        self._manager = StreamableHTTPSessionManager(
            app=self._server, json_response=True, stateless=True,
            security_settings=TransportSecuritySettings(enable_dns_rebinding_protection=False))
        async with self._manager.run():
            yield
        self._manager = None

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        """ASGI 入口：先鉴权、设置身份，再交给 MCP SDK 处理协议。"""
        if scope["type"] != "http":
            return
        if self._manager is None:
            await JSONResponse({"error": "MCP 服务未启动"}, status_code=503)(scope, receive, send)
            return
        token = _bearer(scope)
        try:
            if not token:
                raise McpAuthError("缺少访问令牌")
            identity = await self._verifier.verify(token)
        except McpAuthError as exc:
            MCP_REQUESTS.labels("unauthorized").inc()
            response = JSONResponse({"error": f"未授权：{exc}。请在知微「个人中心 → 访问令牌」生成令牌"},
                                    status_code=401, headers={"WWW-Authenticate": "Bearer"})
            await response(scope, receive, send)
            return
        # contextvar 在这里设置，SDK 在同一请求的任务里调用工具，回调 Java 时自动带上身份头
        set_identity(identity["userId"], identity["tenantId"])
        if self._configs is not None:
            await self._configs.activate(identity["tenantId"])
        scope.setdefault("state", {})["zhiwei_identity"] = identity
        MCP_REQUESTS.labels("ok").inc()
        await self._manager.handle_request(scope, receive, send)

    async def _list_tools(self, ctx, params) -> types.ListToolsResult:
        return types.ListToolsResult(tools=self._tools)

    async def _call_tool(self, ctx, params: types.CallToolRequestParams) -> types.CallToolResult:
        spec = TOOL_REGISTRY.get(params.name)
        if spec is None:
            return _error(f"未知工具：{params.name}")
        identity = _identity_of(ctx)
        if identity is None:
            return _error("缺少调用身份")
        arguments = dict(params.arguments or {})
        try:
            kb_id, kb_ids, excluded = await self._scope(spec, arguments, identity["userId"])
            result = await self._executor.execute(spec.name, arguments, kb_id=kb_id, user_id=identity["userId"],
                                                  top_k=self._top_k, excluded_doc_ids=excluded, kb_ids=kb_ids)
        except (ValueError, JavaServiceError) as exc:
            return _error(str(exc))
        except Exception as exc:  # noqa: BLE001
            logger.warning("mcp tool %s failed: %s", spec.name, exc)
            return _error(f"{spec.label}执行失败：{exc}")
        return types.CallToolResult(content=[types.TextContent(type="text", text=_render(result))],
                                    structured_content=_structured(result))

    async def _scope(self, spec: ToolSpec, arguments: dict,
                     user_id: str) -> tuple[str | None, tuple[str, ...], frozenset[str]]:
        """检索类工具：算出检索范围和要排除的文档，返回 (指定的知识库, 检索范围, 排除的文档)；其他工具不涉及知识库。"""
        kb_id = str(arguments.pop("knowledge_base_id", "") or "").strip() or None
        if not spec.retrieves:
            return kb_id, (), frozenset()
        if not kb_id:
            # 没有指定：和网页端没绑定知识库的会话一样，检索可读的全部知识库
            scope = await self._java.search_scope(user_id)
            return None, tuple(scope.get("knowledgeBaseIds") or ()), frozenset(scope.get("excluded") or [])
        # 读不了的知识库 Java 返回 403；能读时返回他看不到的文档（密级高于他、已过期、未就绪）
        restrictions = await self._java.restricted_documents(kb_id, user_id)
        return kb_id, (kb_id,), frozenset(restrictions.get("excluded") or [])


def _bearer(scope: Scope) -> str | None:
    for key, value in scope.get("headers", []):
        if key == b"authorization":
            text = value.decode("latin-1").strip()
            if text[:7].lower() == "bearer ":
                return text[7:].strip() or None
    return None


def _identity_of(ctx) -> dict | None:
    request = getattr(ctx, "request", None)
    state = getattr(request, "scope", {}).get("state", {}) if request is not None else {}
    return state.get("zhiwei_identity")


def _error(message: str) -> types.CallToolResult:
    return types.CallToolResult(content=[types.TextContent(type="text", text=message)], is_error=True)


def _render(result) -> str:
    """给模型读的文本：检索结果按"[n]《标题》正文"列出，便于客户端的模型引用出处。"""
    if not result.chunks:
        return result.summary
    lines = [result.summary, ""]
    for index, chunk in enumerate(result.chunks, start=1):
        text = chunk.text if len(chunk.text) <= _CHUNK_CHARS else chunk.text[:_CHUNK_CHARS - 1] + "…"
        lines.append(f"[{index}]《{chunk.title}》（文档 ID {chunk.doc_id}，相关度 {chunk.score}）\n{text}\n")
    return "\n".join(lines)


def _structured(result) -> dict:
    """结构化结果，给能直接解析 JSON 的客户端使用。"""
    return {
        "summary": result.summary,
        "chunks": [{"documentId": c.doc_id, "title": c.title, "text": c.text, "score": c.score}
                   for c in result.chunks],
    }
