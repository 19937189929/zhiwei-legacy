"""依赖装配。

进程内只有一份各服务实例，在模块导入时构建完成，API 路由与生命周期钩子直接引用
``container``。没有引入 DI 框架，依赖关系在 ``build_container`` 里一目了然。
"""
from __future__ import annotations

from dataclasses import dataclass

from app.core.config import settings
from app.services.agent import AgentService
from app.services.discovery import NacosDiscovery
from app.services.embedder import EmbeddingService
from app.services.index_store import IndexStore
from app.services.ingestion import IngestionService
from app.services.java_client import JavaClient
from app.mcp_server import McpService
from app.services.llm.openai_compat import OpenAICompatClient
from app.services.milvus_store import MilvusIndexStore
from app.services.reconciler import IndexReconciler
from app.services.retrieval import RetrievalService
from app.services.provider import ProviderResolver
from app.services.runtime_config import TenantConfigStore
from app.services.tools import ToolExecutor
from app.workers.ingest_worker import IngestWorker


@dataclass
class Container:
    """对外暴露的服务实例集合，只包含路由和生命周期需要直接访问的对象。

    Attributes:
        settings: 全局 ``Settings`` 实例。
        runtime: 按企业的 Agent 配置缓存（含企业接入的模型服务），各入口激活、``/v1/config/invalidate`` 清除。
        provider: 模型服务解析器（读当前企业的配置），连通性测试用它解析页面上的值。
        llm: 模型对话客户端，连通性测试直接调用。
        embedder: 向量服务，连通性测试直接调用。
        java: 调用 Java 内部接口的 HTTP 客户端，应用关闭时需要 ``close()``。
        agent: 问答主流程，``/v1/agent/stream`` 调用。
        ingestion: 文档解析流水线，由 ``worker`` 驱动。
        worker: RabbitMQ 消费者，随应用生命周期启停。
        discovery: Nacos 注册与发现，随应用生命周期注册/注销；health 接口展示其状态。
        store: 分块索引（Milvus 或本地 JSON），health 接口展示其连接状态。
        reconciler: 检索库对账任务，随应用生命周期启停。
        mcp: MCP 端点（外部 AI 助手接入），挂在 ``/mcp``，随应用生命周期启停。
    """

    settings: object
    runtime: TenantConfigStore
    provider: ProviderResolver
    llm: OpenAICompatClient
    embedder: EmbeddingService
    java: JavaClient
    agent: AgentService
    ingestion: IngestionService
    worker: IngestWorker
    discovery: NacosDiscovery
    store: object
    reconciler: IndexReconciler
    mcp: McpService


def build_index_store():
    """按 ``VECTOR_STORE`` 选择索引后端。Milvus 客户端延迟连接，这里不会访问网络。"""
    if settings.vector_store.lower() == "local":
        return IndexStore(settings.index_dir)
    return MilvusIndexStore(settings.milvus_uri, settings.milvus_token, settings.milvus_collection_prefix)


def build_container() -> Container:
    """按依赖顺序创建全部服务实例。

    副作用：创建数据目录与索引目录。不会连接 RabbitMQ、Nacos 或 Java。
    """
    settings.ensure_dirs()

    # 模型服务取当前任务所服务企业的配置；对话与向量共用，保证两者用同一家企业的接口地址和密钥
    provider = ProviderResolver(settings)
    store = build_index_store()
    embedder = EmbeddingService(settings, provider)
    # 检索与解析共用同一个 embedder 和 store，保证入库向量与查询向量出自同一套实现
    retrieval = RetrievalService(store, embedder, settings)
    # 注册与发现共用一个 Nacos 客户端：JavaClient 每次请求前经它解析 Java 服务地址
    discovery = NacosDiscovery(settings)
    java = JavaClient(settings, discovery)
    # 企业配置按需从运营服务拉取；解析、问答、MCP 共用同一份缓存
    runtime = TenantConfigStore(java, settings.agent_config_ttl_seconds)
    llm = OpenAICompatClient(settings, provider)
    tools = ToolExecutor(retrieval, java, settings.tool_timeout_seconds)
    agent = AgentService(settings, runtime, retrieval, tools, java, llm)
    ingestion = IngestionService(settings, embedder, store, java, runtime)
    worker = IngestWorker(settings, ingestion)
    reconciler = IndexReconciler(store, java, settings.index_reconcile_interval_seconds,
                                 settings.index_reconcile_initial_delay_seconds)
    # MCP 与网页端问答共用同一个工具执行器：同一张工具表、同一套超时与身份透传
    mcp = McpService(tools, java, settings.retrieval_top_k, runtime)
    return Container(settings, runtime, provider, llm, embedder, java, agent, ingestion, worker, discovery, store,
                     reconciler, mcp)


container = build_container()
