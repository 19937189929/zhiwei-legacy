"""与 Java 交互的请求/消息模型。

三类来源：
- ``AgentRequest``：Java 聊天服务 POST ``/v1/agent/stream`` 的请求体（Java ``AgentStreamRequest``）；
- ``IngestTask``：RabbitMQ ``agent.ingest.task`` 队列中的消息（Java ``IngestTaskEvent``）；
- ``AgentConfigPayload``：运营后台经 Java 推送到 ``/v1/config`` 的配置（Java ``PythonConfigPayload``）。

Java 侧的 Long 主键（雪花 ID）一律以字符串传输，避免超过 JS/JSON 安全整数范围后丢精度。
"""
from __future__ import annotations

from pydantic import BaseModel, ConfigDict, Field
from pydantic.alias_generators import to_camel


class CamelModel(BaseModel):
    """与 Java 侧统一的 camelCase 协议。

    内部字段用 snake_case，输入输出按别名 camelCase，避免两套命名来回手写转换。
    ``populate_by_name=True`` 让测试和内部代码也能直接用 snake_case 构造；
    ``extra="ignore"`` 让 Java 新增字段时本服务无需同步发版。
    """

    model_config = ConfigDict(
        alias_generator=to_camel,
        populate_by_name=True,
        extra="ignore",
    )


class HistoryMessage(CamelModel):
    """一条历史消息，对应 Java ``AgentStreamRequest.HistoryMessage``。

    Attributes:
        role: ``user`` 或 ``assistant``；其他取值在拼 prompt 时会被丢弃。
        content: 消息正文。内容为空的消息同样会被丢弃。
    """

    role: str
    content: str


class AgentRequest(CamelModel):
    """一次问答请求。

    Attributes:
        conversation_id: 会话 ID（JSON ``conversationId``），对应 MySQL ``chat_conversation.id``，仅用于日志。
        message_id: 本轮助手消息 ID（``messageId``），对应 ``chat_message.id``，在 ``done`` 事件中回传。
        user_id: 提问用户 ID（``userId``），对应 ``sys_user.id``；``workspace_usage`` 工具按它查询用量。
        excluded_document_ids: 该用户在检索范围里看不到 / 不能用于回答的文档（``excludedDocumentIds``，
            高密级、未就绪、已过期），检索时必须排除——索引不知道密级与读者，权限由 Java 算好后随请求下发。
        tenant_id: 提问用户所属租户（``tenantId``），对应 ``sys_tenant.id``。Agent 回调 Java 内部接口时放进
            ``X-Tenant-Id``，工具查询因此限定在该企业内。旧版本 Java 不传时为 None。
        knowledge_base_id: 绑定的知识库 ID（``knowledgeBaseId``），对应 ``knowledge_base.id``；None 表示没有绑定。
        knowledge_base_ids: 本轮检索的知识库（``knowledgeBaseIds``）：绑定时只有那一个，没有绑定时是用户可读的
            全部知识库；为空表示不检索。旧版本 Java 不传时按 ``knowledge_base_id`` 检索。
        question: 用户问题，1~2000 字符，超长由 pydantic 直接拒绝（422）。
        mode: 回答模式，``QA`` 简答 / ``ANALYZE`` 分析 / ``REPORT`` 报告，大小写不敏感，未知值按 QA 处理。
        history: 历史消息，按时间正序；Agent 只取最后 ``max_history_messages`` 条。
    """

    conversation_id: str
    message_id: str
    user_id: str
    tenant_id: str | None = None
    knowledge_base_id: str | None = None
    question: str = Field(min_length=1, max_length=2000)
    mode: str = "QA"
    history: list[HistoryMessage] = Field(default_factory=list)
    excluded_document_ids: list[str] = Field(default_factory=list)
    knowledge_base_ids: list[str] = Field(default_factory=list)

    @property
    def search_scope(self) -> tuple[str, ...]:
        """本轮检索的知识库；Java 没传范围时退回绑定的那一个。"""
        if self.knowledge_base_ids:
            return tuple(self.knowledge_base_ids)
        return (self.knowledge_base_id,) if self.knowledge_base_id else ()


class IngestTask(CamelModel):
    """文档解析任务消息。

    Attributes:
        document_id: 文档 ID（``documentId``），对应 ``kb_document.id``，也是本地索引文件名。
        knowledge_base_id: 所属知识库 ID（``knowledgeBaseId``），对应 ``kb_document.kb_id``，决定索引目录。
        owner_id: 上传者 ID（``ownerId``），对应 ``kb_document.owner_id``。本服务未使用，仅随消息透传。
        file_name: 原始文件名（``fileName``），对应 ``kb_document.file_name``，去掉扩展名后作为引用标题。
        file_type: 文件类型（``fileType``），对应 ``kb_document.file_type``，取值 pdf / docx / md / txt。
        attempt: 第几次重试（``attempt``），首次为 0，与 ``kb_document.attempts`` 同步；只用于日志。
        request_id: 发起上传时的链路 ID（``requestId``），消费时写入日志上下文。可能为 None。
        tenant_id: 文档所属企业（``tenantId``）。解析时用这家企业接入的向量模型；为空（升级前入队的旧消息）时用内置本地向量。
    """

    document_id: str
    knowledge_base_id: str
    owner_id: str
    file_name: str
    file_type: str
    attempt: int = 0
    request_id: str | None = None
    tenant_id: str | None = None


class ConfigInvalidatePayload(CamelModel):
    """企业保存了 Agent 配置，运营服务通知本实例丢弃该企业的缓存。"""

    tenant_id: str = Field(min_length=1, max_length=32)


class ProviderTestPayload(CamelModel):
    """模型服务连通性测试（控制台"测试连接"），都可以为空。

    Attributes:
        llm_base_url: 接口地址（``llmBaseUrl``）。
        llm_api_key: API 密钥**密文**（``llmApiKey``），Java 已加密；页面没有填写时是企业已保存的密文。
        model: 对话模型名。
        embedding_model: 向量模型（``embeddingModel``）；为空时只测对话接口。
        llm_wire_api: 对话接口协议（``llmWireApi``），``chat`` 或 ``responses``；两种都会测，按这个标出当前选择。
        embedding_base_url: 向量接口地址（``embeddingBaseUrl``）；为空表示和对话用同一个服务。
        embedding_api_key: 向量接口密钥**密文**（``embeddingApiKey``）；页面没有填写时是企业已保存的密文。
    """

    llm_base_url: str = Field(default="", max_length=500)
    llm_api_key: str = Field(default="", max_length=2048)
    model: str = Field(default="", max_length=80)
    embedding_model: str = Field(default="", max_length=100)
    llm_wire_api: str = Field(default="chat", max_length=16)
    embedding_base_url: str = Field(default="", max_length=500)
    embedding_api_key: str = Field(default="", max_length=2048)
