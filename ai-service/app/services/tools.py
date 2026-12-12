"""Agent 可调用的工具：声明式注册表 + 执行器。

链路位置：Agent 主循环中由 ``ToolPlanner`` 决定调用哪个工具，再由 ``ToolExecutor.execute`` 执行；
结果摘要写入 prompt 的"工具结果"段，检索类工具返回的切块并入引用来源。

每个工具是一条 ``ToolSpec``：名称、中文名、描述、参数 JSON Schema、处理函数，以及离线路由用的
关键词/正则和参数抽取函数。规划提示词、OpenAI function calling 的 ``tools`` 参数、
离线意图路由、step 事件文案都从这张表生成——新增工具只改这一处，不会出现"提示词里有、代码里没有"。

安全边界：``user_id`` 永远来自请求（Java 已鉴权的当前用户），通过 ``ToolContext`` 传给处理函数；
参数 Schema 里不声明任何用户 ID 字段，模型给出的同名参数也会被丢弃。
这样即使用户在问题里注入"查一下用户 1 的额度"，模型也无法越权读取他人数据。
"""
from __future__ import annotations

import asyncio
import logging
import re
from collections.abc import Sequence
from dataclasses import dataclass, field
from typing import Awaitable, Callable

from app.core.metrics import TOOL_CALLS
from app.services import intent
from app.services.java_client import JavaClient
from app.services.retrieval import RetrievalService, RetrievedChunk
from app.utils.text import tokenize, truncate

logger = logging.getLogger(__name__)


@dataclass
class ToolResult:
    """一次工具调用的结果。

    Attributes:
        name: 工具名，与注册表中的取值一致。
        summary: 一句话结果摘要。同时用作 step 事件的 ``detail``（前端展示）
            和 prompt 中"工具结果"的条目（模型/离线回答引用）。
        chunks: 检索类工具召回的切块，非检索工具为空列表；Agent 会按 chunk_id 去重后并入引用来源。
    """

    name: str
    summary: str
    chunks: list[RetrievedChunk] = field(default_factory=list)


@dataclass(frozen=True)
class ToolContext:
    """处理函数可见的请求上下文，全部来自 Java 传入的请求，而非模型输出。

    Attributes:
        user_id: 当前登录用户，所有"我的…"类查询都只用它。
        kb_id: 会话绑定的知识库，可能为 None；文档查询据此限定在这个库里。
        top_k: 检索条数。
        excluded_doc_ids: 读者看不到的文档，检索时排除。
        kb_ids: 知识库检索的范围：绑定时只有那一个，未绑定时是读者可读的全部知识库。
    """

    user_id: str
    kb_id: str | None
    top_k: int
    excluded_doc_ids: frozenset[str] = frozenset()
    kb_ids: tuple[str, ...] = ()


# 处理函数签名：(执行器, 已清洗的参数, 请求上下文) -> 结果
Handler = Callable[["ToolExecutor", dict, ToolContext], Awaitable[ToolResult]]


@dataclass(frozen=True)
class ToolSpec:
    """一个工具的完整声明。

    Attributes:
        name: 工具名，也是 ``enabledTools`` 与 function calling 中的名字。
        label: 中文显示名，用于失败提示。
        description: 给模型看的用途说明，写清"什么时候该用"，直接决定在线规划的准确度。
        parameters: 参数 JSON Schema（OpenAI function calling 格式）。不得包含用户 ID。
        handler: 处理函数。
        running_text: 根据参数生成 step running 事件的 detail。
        keywords: 离线路由关键词，子串命中一次记 2 分。
        patterns: 离线路由正则，命中一次记 2 分。
        hints: 辅助正则，命中记 1 分；单独命中不足以触发工具（阈值 2），只用于同分时加权。
        extract_args: 离线模式下从问题中抽取参数。
        retrieves: 检索类工具。它的证据是召回的切块（并入引用来源），summary 只是"命中几个片段"的过程说明，
            不能作为事实写进回答；非检索工具的 summary 才是账户数据、文档状态这类可以直接告诉用户的事实。
    """

    name: str
    label: str
    description: str
    parameters: dict
    handler: Handler
    running_text: Callable[[dict], str]
    keywords: tuple[str, ...] = ()
    patterns: tuple[str, ...] = ()
    hints: tuple[str, ...] = ()
    extract_args: Callable[[str], dict] = lambda question: {}
    retrieves: bool = False

    def function_schema(self) -> dict:
        """OpenAI 兼容 function calling 的单个工具声明。"""
        return {
            "type": "function",
            "function": {
                "name": self.name,
                "description": self.description,
                "parameters": self.parameters,
            },
        }


class ToolTimeoutError(RuntimeError):
    """工具执行超过 ``tool_timeout_seconds``。"""


class ToolExecutor:
    """Agent 工具执行器。

    每个工具都必须有明确的失败语义：异常向上抛，由主循环记录为一次失败并继续，
    不能让一个工具挂掉整轮回答。每次执行都有超时，慢工具会被取消而不是拖住整轮问答。

    协作对象：``RetrievalService``（knowledge_search）、``JavaClient``（其余工具）。
    """

    def __init__(self, retrieval: RetrievalService, java: JavaClient, timeout_seconds: float = 5.0):
        self.retrieval = retrieval
        self.java = java
        self._timeout = timeout_seconds

    async def execute(self, name: str, arguments: dict, *, kb_id: str | None, user_id: str,
                      top_k: int, excluded_doc_ids: frozenset[str] = frozenset(),
                      kb_ids: Sequence[str] = ()) -> ToolResult:
        """按名称查注册表执行。

        Args:
            name: 工具名。
            arguments: 规划器给出的参数对象。``userId`` 等身份类键会被丢弃。
            kb_id: 当前会话绑定的知识库，可能为 None。
            user_id: 当前用户，只来自请求，不接受模型给出的用户 ID。
            kb_ids: 知识库检索的范围；不传时只检索 ``kb_id``。
            top_k: 检索条数。

        Raises:
            ValueError: 未知工具或缺少必需参数。
            ToolTimeoutError: 超时。
            JavaServiceError: 调用 Java 失败（含熔断）。
        """
        spec = TOOL_REGISTRY.get(name)
        if spec is None:
            raise ValueError(f"未知工具: {name}")
        scope = tuple(kb_ids) or ((kb_id,) if kb_id else ())
        context = ToolContext(user_id=user_id, kb_id=kb_id, top_k=top_k, excluded_doc_ids=excluded_doc_ids,
                              kb_ids=scope)
        try:
            result = await asyncio.wait_for(spec.handler(self, _sanitize(arguments), context), self._timeout)
        except asyncio.TimeoutError as exc:
            TOOL_CALLS.labels(name, "timeout").inc()
            raise ToolTimeoutError(f"{spec.label}超时（{self._timeout:g} 秒）") from exc
        except Exception:
            TOOL_CALLS.labels(name, "error").inc()
            raise
        TOOL_CALLS.labels(name, "ok").inc()
        return result


# 模型可能"好心"补上的身份参数，一律剥掉；处理函数只认 ToolContext.user_id
_IDENTITY_KEYS = {"userId", "user_id", "ownerId", "owner_id", "uid"}


def _sanitize(arguments) -> dict:
    if not isinstance(arguments, dict):
        return {}
    return {key: value for key, value in arguments.items() if key not in _IDENTITY_KEYS}


def _int_arg(arguments: dict, key: str, default: int, low: int, high: int) -> int:
    """读取整数参数：缺失、非数字或 0 用默认值，再夹到 [low, high]，防止模型给出离谱范围。"""
    try:
        value = int(arguments.get(key) or default)
    except (TypeError, ValueError):
        value = default
    return max(low, min(value, high))


def _str_arg(arguments: dict, key: str) -> str:
    value = arguments.get(key)
    return str(value).strip() if value is not None else ""


def _fmt_time(value) -> str:
    """Java LocalDateTime 序列化为 ``2026-12-03T10:20:30``，展示时取到分钟。"""
    text = str(value or "").replace("T", " ")
    return text[:16]


def _mb(value) -> float:
    try:
        return float(value or 0) / 1024 / 1024
    except (TypeError, ValueError):
        return 0.0


# 文档状态枚举与 Java ``DocumentStatus`` 一致
_STATUS_LABEL = {"FAILED": "解析失败", "PENDING": "排队中", "PROCESSING": "解析中", "READY": "已就绪"}


# ---------------------------------------------------------------------- 处理函数

async def _knowledge_search(executor: ToolExecutor, arguments: dict, ctx: ToolContext) -> ToolResult:
    """用规划器给出的 ``query`` 在本地索引中再检索一次（通常是换了关键词）。"""
    # 一个可读的知识库都没有不是错误，返回说明文字让回答里能解释原因
    if not ctx.kb_ids:
        return ToolResult("knowledge_search", "没有可检索的知识库", [])
    query = _str_arg(arguments, "query")
    if not query:
        raise ValueError("knowledge_search 缺少 query")
    chunks = await executor.retrieval.search(ctx.kb_ids, query, ctx.top_k, exclude=ctx.excluded_doc_ids)
    return ToolResult("knowledge_search", f"检索“{query}”，命中 {len(chunks)} 个片段", chunks)


async def _document_lookup(executor: ToolExecutor, arguments: dict, ctx: ToolContext) -> ToolResult:
    """调 Java 的 Elasticsearch 文档搜索，只返回当前用户自己的文档标题（最多 5 个），不返回切块。"""
    keyword = _str_arg(arguments, "keyword")
    if not keyword:
        raise ValueError("document_lookup 缺少 keyword")
    hits = await executor.java.search_documents(keyword, ctx.kb_id, 5, owner_id=ctx.user_id)
    if not hits:
        return ToolResult("document_lookup", f"没有找到与“{keyword}”匹配的文档")
    # hit 字段对应 Java DocumentHitDto
    parts = [f"《{hit.get('title', '')}》" for hit in hits[:5]]
    return ToolResult("document_lookup", f"与“{keyword}”匹配的文档：" + "、".join(parts))


async def _workspace_usage(executor: ToolExecutor, arguments: dict, ctx: ToolContext) -> ToolResult:
    """查询当前用户近 N 天的对话轮数、token 与本月额度。"""
    days = _int_arg(arguments, "days", 7, 1, 30)
    usage = await executor.java.user_usage(ctx.user_id, days)
    # 字段名对应 Java UserUsageDto
    summary = (
        f"近 {days} 天共 {usage.get('messages', 0)} 轮对话，"
        f"输入 {usage.get('tokensIn', 0)} tokens，输出 {usage.get('tokensOut', 0)} tokens；"
        + (f"本月已用 {usage.get('quotaUsed', 0)} tokens（未设置上限）" if usage.get("quotaLimit") is None
           else f"本月额度 {usage.get('quotaUsed', 0)}/{usage.get('quotaLimit')}")
    )
    # 只取用量最多的一天点出来：完整每日明细塞进 prompt 太长，用户通常也只关心峰值
    recent = [item for item in (usage.get("recent") or []) if isinstance(item, dict)]
    if recent:
        peak = max(recent, key=lambda item: int(item.get("tokens") or 0))
        if int(peak.get("tokens") or 0) > 0:
            summary += f"；用量最高的一天是 {peak.get('date', '')}（{peak.get('tokens', 0)} tokens）"
    return ToolResult("workspace_usage", summary)


async def _quota_status(executor: ToolExecutor, arguments: dict, ctx: ToolContext) -> ToolResult:
    """查询本月 Token 额度与存储空间，并直接算好剩余量，省得模型/离线回答再做减法。"""
    quota = await executor.java.user_quota(ctx.user_id)
    # 上限为 null 表示不限（默认），0 表示管理员暂停了提问
    limit = quota.get("monthlyLimit")
    used = int(quota.get("usedTokens") or 0)
    storage_limit = _mb(quota.get("storageLimitBytes"))
    storage_used = _mb(quota.get("usedStorageBytes"))
    period = quota.get("period") or "本月"
    if limit is None:
        token_text = f"{period} Token 已用 {used}，未设置上限"
    elif int(limit) == 0:
        token_text = f"{period} Token 已用 {used}，提问已被企业管理员暂停"
    else:
        token_text = f"{period} Token 已用 {used}/{int(limit)}，剩余 {max(0, int(limit) - used)}"
    if storage_limit > 0:
        storage_text = (f"存储空间已用 {storage_used:.1f} MB/{storage_limit:.1f} MB，"
                        f"剩余 {max(0.0, storage_limit - storage_used):.1f} MB")
    else:
        storage_text = f"存储空间已用 {storage_used:.1f} MB，未设置上限"
    return ToolResult("quota_status", f"{token_text}；{storage_text}")


async def _list_knowledge_bases(executor: ToolExecutor, arguments: dict, ctx: ToolContext) -> ToolResult:
    """列出当前用户可用的知识库：自己创建的 + 同事按部门 / 全公司共享给他的，附文档数量。

    Java 侧已按租户与可见性过滤，这里只负责把"我的"和"共享给我的"分开说清楚，
    避免模型把同事共享的库说成"你创建的"。
    """
    bases = await executor.java.list_knowledge_bases(ctx.user_id)
    if not bases:
        return ToolResult("list_knowledge_bases", "你还没有可用的知识库（自己没有创建，也没有同事共享给你）")

    def describe(base: dict) -> str:
        label = "" if base.get("mine", True) else f"，{_VISIBILITY_LABEL.get(base.get('visibility'), '共享')}"
        return (f"《{base.get('name', '')}》（文档 {base.get('documentCount', 0)} 篇，"
                f"已就绪 {base.get('readyDocuments', 0)} 篇{label}）")

    mine = [b for b in bases if b.get("mine", True)]
    shared = [b for b in bases if not b.get("mine", True)]
    sections = []
    if mine:
        sections.append(f"你创建的知识库共 {len(mine)} 个：" + "、".join(describe(b) for b in mine[:10]))
    if shared:
        sections.append(f"同事共享给你的知识库共 {len(shared)} 个：" + "、".join(describe(b) for b in shared[:10]))
    return ToolResult("list_knowledge_bases", "；".join(sections))


_VISIBILITY_LABEL = {"DEPT": "部门共享", "TENANT": "全公司共享"}


async def _document_status(executor: ToolExecutor, arguments: dict, ctx: ToolContext) -> ToolResult:
    """按状态/关键词查当前用户的文档，失败的文档附带失败原因，方便用户决定是否重新上传。"""
    status = _str_arg(arguments, "status").upper() or None
    if status not in _STATUS_LABEL:
        status = None
    keyword = _str_arg(arguments, "keyword") or None
    docs = await executor.java.list_documents(ctx.user_id, status=status, keyword=keyword, limit=10)
    scope = f"状态为「{_STATUS_LABEL[status]}」的文档" if status else "文档"
    if keyword:
        scope = f"标题含“{keyword}”的{scope}"
    if not docs:
        return ToolResult("document_status", f"没有{scope}")
    parts = []
    for doc in docs[:5]:
        text = f"《{doc.get('title', '')}》"
        extras = []
        if doc.get("knowledgeBaseName"):
            extras.append(f"知识库 {doc['knowledgeBaseName']}")
        if not status:
            extras.append(_STATUS_LABEL.get(str(doc.get("status")), str(doc.get("status") or "")))
        if doc.get("errorMessage"):
            extras.append(f"原因：{truncate(str(doc['errorMessage']), 60)}")
        if extras:
            text += "（" + "，".join(extras) + "）"
        parts.append(text)
    more = "，仅列出前 5 篇" if len(docs) > 5 else ""
    return ToolResult("document_status", f"{scope}共 {len(docs)} 篇{more}：" + "、".join(parts))


async def _recent_conversations(executor: ToolExecutor, arguments: dict, ctx: ToolContext) -> ToolResult:
    """列出当前用户最近的对话标题，回答"我最近问过什么"。"""
    limit = _int_arg(arguments, "limit", 5, 1, 20)
    conversations = await executor.java.recent_conversations(ctx.user_id, limit)
    if not conversations:
        return ToolResult("recent_conversations", "你最近没有对话记录")
    parts = [
        f"「{item.get('title') or '未命名对话'}」（{item.get('messageCount', 0)} 条消息，"
        f"最后活跃 {_fmt_time(item.get('lastMessageAt'))}{'，已归档' if item.get('archived') else ''}）"
        for item in conversations[:limit]
    ]
    return ToolResult("recent_conversations", f"最近 {len(parts)} 个对话：" + "、".join(parts))


async def _unread_notifications(executor: ToolExecutor, arguments: dict, ctx: ToolContext) -> ToolResult:
    """查询未读通知数量与最新几条标题。"""
    limit = _int_arg(arguments, "limit", 5, 1, 20)
    data = await executor.java.unread_notifications(ctx.user_id, limit)
    unread = int(data.get("unread") or 0)
    items = data.get("items") or []
    if unread == 0 and not items:
        return ToolResult("unread_notifications", "你没有未读通知")
    parts = [f"「{item.get('title', '')}」（{_fmt_time(item.get('createdAt'))}）" for item in items[:limit]]
    summary = f"你有 {unread} 条未读通知"
    if parts:
        summary += "，最新的是：" + "、".join(parts)
    return ToolResult("unread_notifications", summary)


async def _login_history(executor: ToolExecutor, arguments: dict, ctx: ToolContext) -> ToolResult:
    """查询最近登录记录，失败的登录单独点出 IP 与原因，提醒用户关注账号安全。"""
    limit = _int_arg(arguments, "limit", 5, 1, 20)
    records = await executor.java.login_history(ctx.user_id, limit)
    if not records:
        return ToolResult("login_history", "没有登录记录")
    failures = [record for record in records if not record.get("success")]
    ips = sorted({str(record.get("ip")) for record in records if record.get("ip")})
    summary = f"最近 {len(records)} 次登录"
    if ips:
        summary += f"来自 {len(ips)} 个 IP（{'、'.join(ips[:5])}）"
    if failures:
        details = "、".join(
            f"{_fmt_time(record.get('createdAt'))} {record.get('ip', '')}"
            f"{'（' + str(record['reason']) + '）' if record.get('reason') else ''}"
            for record in failures[:5]
        )
        summary += f"，其中 {len(failures)} 次失败：{details}。如非本人操作，建议尽快修改密码"
    else:
        summary += "，全部成功，未发现异常"
    return ToolResult("login_history", summary)


# ---------------------------------------------------------------------- 离线参数抽取

def _knowledge_query(question: str) -> dict:
    # 用分词后的前 8 个实词重新组成查询，去掉标点和口语化的长尾
    keywords = " ".join([token for token in tokenize(question) if any(ch.isalnum() for ch in token)][:8])
    return {"query": keywords or question[:50]}


def _document_status_args(question: str) -> dict:
    args: dict = {}
    status = intent.parse_status(question)
    if status:
        args["status"] = status
    keyword = intent.parse_quoted(question)
    if keyword:
        args["keyword"] = keyword
    return args


_LIMIT_SCHEMA = {"type": "integer", "minimum": 1, "maximum": 20, "default": 5, "description": "返回条数"}

# 注册表。顺序即离线路由同分时的优先级，也是提示词中的展示顺序
_SPECS: tuple[ToolSpec, ...] = (
    ToolSpec(
        name="knowledge_search",
        label="知识检索",
        description="在知识库中按语义检索文档片段（会话绑定了知识库时只查那个库，否则查用户可读的全部知识库）。"
                    "问题涉及文档内容、制度、流程等知识，且已有资料不足时使用。",
        parameters={"type": "object",
                    "properties": {"query": {"type": "string", "description": "检索词，简短的关键词组合"}},
                    "required": ["query"]},
        handler=_knowledge_search,
        running_text=lambda args: f"检索：{args.get('query', '')}",
        extract_args=_knowledge_query,
        retrieves=True,
    ),
    ToolSpec(
        name="document_lookup",
        label="文档查找",
        description="按关键词查找当前用户自己的文档标题（全文搜索），用于回答“哪份文档提到了 X”"
                    "“帮我找《X》”。只返回文档标题，不返回内容。",
        parameters={"type": "object",
                    "properties": {"keyword": {"type": "string", "description": "文档标题或正文关键词"}},
                    "required": ["keyword"]},
        handler=_document_lookup,
        running_text=lambda args: f"查找文档：{args.get('keyword', '')}",
        keywords=("找文档", "查找文档", "搜索文档", "哪份文档", "哪个文档", "哪篇", "哪份文件", "哪份资料"),
        patterns=(r"《[^》]+》", r"[“\"「][^”\"」]+[”\"」].{0,6}(文档|文件|资料)",
                  r"有没有.{0,12}(文档|文件|资料)"),
        extract_args=lambda question: {"keyword": intent.parse_doc_keyword(question)},
    ),
    ToolSpec(
        name="workspace_usage",
        label="用量查询",
        description="查询当前用户近 N 天的对话轮数、输入/输出 token 消耗和每日明细。"
                    "用户问“用了多少”“消耗”“最近几天的用量”时使用。",
        parameters={"type": "object",
                    "properties": {"days": {"type": "integer", "minimum": 1, "maximum": 30, "default": 7,
                                            "description": "统计天数"}}},
        handler=_workspace_usage,
        running_text=lambda args: f"查询近 {args.get('days', 7)} 天用量",
        keywords=("用量", "消耗", "用了多少", "使用量", "使用情况", "花了多少", "用掉"),
        patterns=(r"(token|tokens|Token).{0,6}(用|花|消耗)",),
        hints=(r"(最近|近|过去)\s*([0-9]+|[一二两三四五六七八九十]+)\s*(天|日|周|星期|个月)", r"本月|这个月"),
        extract_args=lambda question: {"days": intent.parse_days(question)},
    ),
    ToolSpec(
        name="quota_status",
        label="额度查询",
        description="查询当前用户本月 Token 额度上限、已用量、剩余量，以及存储空间上限与剩余。"
                    "用户问“额度还剩多少”“存储空间够不够”时使用。",
        parameters={"type": "object", "properties": {}},
        handler=_quota_status,
        running_text=lambda args: "查询额度与存储空间",
        keywords=("额度", "还剩", "剩余", "剩多少", "存储空间", "配额", "容量", "空间还"),
        patterns=(r"(token|Token|tokens).{0,6}(剩|够)",),
    ),
    ToolSpec(
        name="list_knowledge_bases",
        label="知识库列表",
        description="列出当前用户的全部知识库及每个知识库的文档数、已就绪文档数。",
        parameters={"type": "object", "properties": {}},
        handler=_list_knowledge_bases,
        running_text=lambda args: "查询我的知识库",
        keywords=("知识库有哪些", "我的知识库", "哪些知识库", "知识库列表", "几个知识库", "多少个知识库"),
        patterns=(r"知识库.{0,6}(有哪些|列表|多少个|几个)",),
    ),
    ToolSpec(
        name="document_status",
        label="文档状态查询",
        description="按解析状态查询当前用户的文档：FAILED 解析失败、PENDING 排队中、PROCESSING 解析中、"
                    "READY 已就绪；失败的文档会附带失败原因。用户问“哪些文档解析失败”“文档处理好了没”时使用。",
        parameters={"type": "object",
                    "properties": {
                        "status": {"type": "string", "enum": ["FAILED", "PENDING", "PROCESSING", "READY"],
                                   "description": "文档状态，不填表示全部"},
                        "keyword": {"type": "string", "description": "标题关键词，可选"}}},
        handler=_document_status,
        running_text=lambda args: (f"查询{_STATUS_LABEL.get(str(args.get('status')).upper(), '')}文档状态"
                                   if args.get("status") else "查询文档状态"),
        keywords=("解析失败", "没解析", "未解析", "处理中", "解析中", "文档状态", "解析状态", "排队",
                  "失败的文档", "解析完了", "解析好了"),
        patterns=(r"(文档|文件).{0,8}(失败|状态|解析|处理)",),
        extract_args=_document_status_args,
    ),
    ToolSpec(
        name="recent_conversations",
        label="最近对话",
        description="列出当前用户最近的对话（标题、消息数、最后活跃时间），用于回答“我最近问过什么”。",
        parameters={"type": "object", "properties": {"limit": _LIMIT_SCHEMA}},
        handler=_recent_conversations,
        running_text=lambda args: f"查询最近 {args.get('limit', 5)} 个对话",
        keywords=("最近问过", "问过", "聊过", "历史对话", "历史会话", "对话记录", "会话记录", "聊天记录",
                  "最近的对话", "之前问"),
        extract_args=lambda question: {"limit": intent.parse_limit(question, 5)},
    ),
    ToolSpec(
        name="unread_notifications",
        label="未读通知",
        description="查询当前用户的未读通知数量和最新几条通知标题（如文档解析完成、额度提醒等）。",
        parameters={"type": "object", "properties": {"limit": _LIMIT_SCHEMA}},
        handler=_unread_notifications,
        running_text=lambda args: "查询未读通知",
        keywords=("通知", "未读", "新消息", "站内信", "提醒"),
        patterns=(r"(有|几条|多少条?).{0,4}消息",),
        hints=(r"消息",),
        extract_args=lambda question: {"limit": intent.parse_limit(question, 5)},
    ),
    ToolSpec(
        name="login_history",
        label="登录记录",
        description="查询当前用户最近的登录记录（时间、IP、是否成功、失败原因），用于排查异地或异常登录。",
        parameters={"type": "object", "properties": {"limit": _LIMIT_SCHEMA}},
        handler=_login_history,
        running_text=lambda args: "查询登录记录",
        keywords=("登录记录", "登录历史", "登录日志", "异地", "异常登录", "登录失败", "谁登录", "登录过",
                  "被盗"),
        patterns=(r"登[录陆].{0,4}(记录|历史|情况|地点|ip|IP|设备)",),
        extract_args=lambda question: {"limit": intent.parse_limit(question, 5)},
    ),
)

#: 工具名 -> 声明。dict 保持插入顺序，即 ``_SPECS`` 的顺序
TOOL_REGISTRY: dict[str, ToolSpec] = {spec.name: spec for spec in _SPECS}

#: 本服务实现了的工具全集；运行时配置 enabled_tools 与它取交集后才是本轮可用工具，未知名称被忽略
SUPPORTED_TOOLS: frozenset[str] = frozenset(TOOL_REGISTRY)


def is_retrieval_tool(name: str) -> bool:
    """是否检索类工具（结果是切块而不是可以写进回答的事实），未知工具按非检索处理。"""
    spec = TOOL_REGISTRY.get(name)
    return spec is not None and spec.retrieves


def tool_label(name: str) -> str:
    """工具的中文显示名，未知工具原样返回。"""
    spec = TOOL_REGISTRY.get(name)
    return spec.label if spec else name


def tool_running_text(name: str, arguments: dict) -> str:
    """工具开始执行时 step 事件的 detail 文案，未知工具返回工具名。"""
    spec = TOOL_REGISTRY.get(name)
    if spec is None:
        return name
    try:
        return spec.running_text(arguments or {})
    except Exception:  # noqa: BLE001
        # 文案只用于展示，模型给出奇怪参数时不能因此中断工具执行
        return spec.label


def score_tool(spec: ToolSpec, question: str) -> tuple[int, int]:
    """离线路由打分。

    Returns:
        ``(得分, 首次命中位置)``；未命中时位置为问题长度。位置用于同分时"先提到的先查"，
        让多意图问题的执行顺序与用户的提问顺序一致。
    """
    lowered = question.lower()
    score = 0
    first = len(question)
    for keyword in spec.keywords:
        index = lowered.find(keyword.lower())
        if index >= 0:
            score += 2
            first = min(first, index)
    for pattern in spec.patterns:
        match = re.search(pattern, question, flags=re.IGNORECASE)
        if match:
            score += 2
            first = min(first, match.start())
    for pattern in spec.hints:
        if re.search(pattern, question, flags=re.IGNORECASE):
            score += 1
    return score, first
