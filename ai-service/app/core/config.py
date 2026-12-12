"""运行配置。

全部配置集中在 ``Settings``，字段名的大写形式即环境变量名（如 ``chunk_size`` 对应 ``CHUNK_SIZE``）。
取值优先级从高到低：构造参数 > 环境变量 > ``.env`` > Nacos 配置中心 > 代码默认值。

Nacos 配置（``NACOS_CONFIG_ENABLED=true`` 时启用）：启动时从命名空间 ``NACOS_NAMESPACE`` 读取
``zhiwei-ai.yaml``（键名即字段名），放可调参数——切块、检索、重排、超时；密钥与连接地址仍由环境变量注入。
模块底部的 ``settings`` 是进程级单例，其余模块直接导入使用。
"""
from __future__ import annotations

import logging
import socket
from pathlib import Path
from typing import Any

import httpx
import yaml
from pydantic import field_validator
from pydantic.fields import FieldInfo
from pydantic_settings import BaseSettings, PydanticBaseSettingsSource, SettingsConfigDict

logger = logging.getLogger(__name__)

#: 最近一次读取 Nacos 配置的结果，``/health`` 展示它：``disabled`` / ``loaded:<命名空间>/<Data ID>:<键数>`` /
#: ``missing:...``（配置不存在）/ ``failed:...``（Nacos 不可达等）
NACOS_CONFIG_STATUS = "disabled"


class Settings(BaseSettings):
    """运行配置。

    所有值都可以用环境变量覆盖，便于 Docker / 本地切换。
    大模型不在这里配置：每家企业在控制台「Agent 配置」里接入自己的模型，按企业拉取（见 ``runtime_config``）。
    企业没有接入时是离线模式：仍可完成解析、检索与抽取式回答，不依赖任何外部模型。
    """

    # extra="ignore"：.env 与 Java 共用时会混入无关变量，忽略而不是报错
    model_config = SettingsConfigDict(env_file=".env", env_file_encoding="utf-8", extra="ignore")

    #: 服务名，目前仅作标识，代码中未引用。
    app_name: str = "zhiwei-ai"
    #: 监听地址。实际由 uvicorn 命令行参数决定（见 Dockerfile），此处仅作记录。
    host: str = "0.0.0.0"
    #: 监听端口，同上；Java 侧 ``agent.ai.base-url`` 默认指向 8000。
    port: int = 8000
    #: 根 logger 级别：DEBUG / INFO / WARNING / ERROR。
    log_level: str = "INFO"

    #: 服务间共享令牌，请求头 ``X-Internal-Token``。必须与 Java 侧 ``agent.internal.token`` 一致，
    #: 双向使用：Java 调本服务时校验它，本服务回调 Java 时也携带它。
    internal_token: str = "zhiwei-internal-dev-token"
    #: 数据根目录，存放本地向量索引（``index/``）。容器内挂载为卷。
    data_dir: Path = Path("./data")

    # 大模型：平台不提供模型，每家企业在控制台「Agent 配置」里接入自己的 OpenAI 兼容接口（地址、密钥、模型名），
    # 由 ``TenantConfigStore`` 按企业从运营服务拉取；没有接入的企业是离线模式（抽取式回答 + 本地向量）。
    #: 调用模型服务的超时，单位秒；对流式请求是单次读超时，不是整段回答的总时长。
    #: 中转站拥堵时在出第一个字之前不发任何数据，60 秒会把本来能返回的请求判为失败，所以给 120 秒。
    llm_timeout_seconds: float = 120.0
    #: 带工具的那一轮模型调用超过这么多秒还没有输出，就并行起快路径（关键词路由执行工具 + 不带工具生成），
    #: 谁先出字用谁（见 ``AgentService._hedged``）。中转站拥堵时带工具的请求可能排队几十秒。0 表示不对冲。
    llm_tool_patience_seconds: float = 10.0
    #: 企业 Agent 配置在本实例内的缓存时间，单位秒。保存配置时运营服务会通知各实例立即丢弃缓存，
    #: 这个时间只决定"通知没送到"的实例最迟多久生效。
    agent_config_ttl_seconds: float = 30.0

    # 扫描件文字识别（OCR），见 app/services/ocr.py
    #: 是否对扫描页做文字识别。关闭后扫描件仍按"未提取到文字"失败。
    ocr_enabled: bool = True
    #: 一篇文档最多识别的页数：一页约 1~2 秒 CPU，几百页的扫描件不能把解析队列堵死。
    ocr_max_pages: int = 100
    #: 渲染倍数（相对 72 DPI）。实测 2.5（约 180 DPI）比更高的倍数识别得更准：放得太大，字之间的空隙会被切成两个字。
    ocr_render_scale: float = 2.5
    #: 文字层少于这么多字的页视为扫描页（页眉页码之类的零星文字不算有文字层）。
    ocr_min_page_chars: int = 10

    # 向量索引
    #: 索引后端：``milvus``（默认，多实例共享）或 ``local``（data/index 下的 JSON 文件，离线演示 / 单测）。
    vector_store: str = "milvus"
    #: Milvus 地址，例如 ``http://127.0.0.1:19530``。
    milvus_uri: str = "http://127.0.0.1:19530"
    #: Milvus 鉴权令牌（``用户名:密码`` 或 API Key），未开启鉴权时留空。
    milvus_token: str = ""
    #: 分块集合名前缀，每个向量空间一个集合：``{前缀}_{空间}_{维度}``。
    milvus_collection_prefix: str = "zw_chunks"
    #: 删除事件处理失败后重新入队前的等待（秒）。
    delete_retry_delay_seconds: float = 5.0
    #: 检索库对账间隔（秒），0 关闭。对账把已删除 / 已被取代文档的残留向量清掉，兜底任何一次漏删。
    index_reconcile_interval_seconds: int = 3600
    #: 启动后首次对账的延迟（秒），避开启动时的连接建立与注册。
    index_reconcile_initial_delay_seconds: int = 120

    # 切块与检索
    #: 目标块长，单位字符。``split_text`` 内部会把小于 200 的值抬到 200。
    chunk_size: int = 700
    #: 相邻块的重叠字符数，内部会限制在 ``[0, chunk_size // 2]``。
    chunk_overlap: int = 100
    #: 切分策略：``structure``（默认）识别章节结构、按节切分、每片带章节路径，PDF 先清洗页眉页脚和目录；
    #: ``legacy`` 是旧的按字数贪心切分，仅用于回退。改了之后在"重新切片"里对存量文档生效。
    chunk_strategy: str = "structure"
    #: 追加的检索词表目录：其中的 ``user_dict.txt``（领域词典）、``synonyms.txt``（同义词）
    #: 在内置词表（``app/resources/lexicon/``）之后加载。为空只用内置词表。
    lexicon_dir: str = ""
    #: 检索默认返回条数，调用方未传 ``top_k`` 时使用。
    retrieval_top_k: int = 6
    #: 是否在召回之后重排序（Rerank）。关闭后直接按 RRF 融合分排序。
    rerank_enabled: bool = True
    #: 交给重排的候选数：融合结果的前 N 个。越大越不容易漏，但远程重排的耗时与费用随之增加。
    rerank_candidates: int = 30
    #: 远程重排服务根地址（兼容 Jina / Cohere / SiliconFlow 的 ``POST {地址}/rerank``），为空时使用本地重排。
    rerank_base_url: str = ""
    #: 远程重排的 API Key，以 ``Bearer`` 方式发送；自部署服务不需要时留空。
    rerank_api_key: str = ""
    #: 远程重排模型，例如 ``BAAI/bge-reranker-v2-m3``。
    rerank_model: str = ""
    #: 远程重排的超时，单位秒；超时退回本地重排。重排在回答前同步执行，不能太长。
    rerank_timeout_seconds: float = 5.0
    #: 拼入 prompt 的资料总长度上限，单位字符，超出部分直接截断。
    max_context_chars: int = 9000
    #: 携带的历史消息条数上限（取最近 N 条，user 与 assistant 各算一条）。
    max_history_messages: int = 10
    #: 问题长度上限，单位字符。目前未被引用，实际限制来自 ``AgentRequest.question`` 的
    #: ``max_length=2000`` 与 ``_clean_question`` 中的截断。
    max_question_chars: int = 2000
    #: 离线模式下逐段输出的间隔，单位秒，用于模拟打字效果；测试中设为 0。
    offline_stream_delay: float = 0.008

    # 与 Java 服务协作
    # 下面三个静态地址在启用 Nacos 时只作兜底：Nacos 不可达或查不到健康实例时才使用
    #: 知识服务 zhiwei-knowledge 的地址，用于拉原文、上报解析进度与结果、按关键词查文档。
    java_knowledge_url: str = "http://127.0.0.1:8082"
    #: 对话服务 zhiwei-chat 的地址，用于 workspace_usage / recent_conversations 工具。
    java_chat_url: str = "http://127.0.0.1:8083"
    #: 用户服务 zhiwei-user 的地址，用于 quota_status / unread_notifications / login_history 工具。
    java_user_url: str = "http://127.0.0.1:8081"
    #: 运营服务 zhiwei-admin 的地址，用于按企业拉取 Agent 配置（含企业接入的模型服务）。
    java_admin_url: str = "http://127.0.0.1:8085"
    #: 调用 Java 的超时，单位秒。下载大文件时需要留足余量。
    java_timeout_seconds: float = 30.0
    #: 单个 Agent 工具的执行超时，单位秒。比 ``java_timeout_seconds`` 短得多：
    #: 工具结果只是回答的补充，宁可跳过一个慢工具，也不能让用户对着空白等 30 秒。
    tool_timeout_seconds: float = 5.0

    # Nacos 服务注册与发现（v1 OpenAPI，与 docker-compose 中的 Nacos 2.3.2 对应，未开启鉴权）
    #: 是否启用 Nacos。关闭后不注册自己，调用 Java 一律使用上面三个静态地址。
    nacos_enabled: bool = True
    #: Nacos 地址，``host:port`` 形式，不带协议与路径。
    nacos_server_addr: str = "127.0.0.1:8848"
    #: 命名空间 ID，即环境：``zhiwei-dev`` / ``zhiwei-test`` / ``zhiwei-prod``，注册发现与配置读取共用。
    #: 必须与 Java 侧 ``NACOS_NAMESPACE`` 一致，否则互相发现不了。空串表示 public（请求中不携带 namespaceId）。
    nacos_namespace: str = "zhiwei-dev"
    #: Nacos 开启鉴权时的账号 / 密码（与 Java 侧 NACOS_USERNAME / NACOS_PASSWORD 相同）；为空表示未开启鉴权。
    nacos_username: str = ""
    nacos_password: str = ""
    #: 分组名，需与 Java 侧 ``spring.cloud.nacos.discovery.group`` 一致，否则互相发现不了。
    nacos_group: str = "DEFAULT_GROUP"
    #: 是否在启动时从 Nacos 读取配置（Data ID 见下）。默认关闭：单测与离线运行不依赖 Nacos；
    #: docker compose 与 Helm 部署时打开。
    nacos_config_enabled: bool = False
    #: 配置的 Data ID，内容是 YAML，键名即本类的字段名（例如 ``chunk_size: 700``）。
    nacos_config_data_id: str = "zhiwei-ai.yaml"
    #: 注册到 Nacos 的服务名，Java 侧按这个名字发现本服务。
    service_name: str = "zhiwei-ai"
    #: 注册的实例 IP：Java 会用它回连本服务，多机部署时必须填宿主机对外可达的地址，而不是 0.0.0.0。
    #: 填 ``auto`` 时取本机主机名解析出的地址——容器里就是容器在 compose 网络里的 IP（见 docker-compose.yml）。
    register_ip: str = "127.0.0.1"
    #: 注册的实例端口，需与 uvicorn 实际监听端口一致。
    register_port: int = 8000
    #: RabbitMQ 连接串，AMQP URL 格式，包含账号密码与 vhost。
    rabbitmq_url: str = "amqp://zhiwei:zhiwei123@127.0.0.1:5672/"
    #: 是否启动 MQ 消费者。本地只调试问答、或跑测试时设为 false。
    rabbitmq_enabled: bool = True
    #: 解析任务队列名，对应 Java ``MqConstants.Q_INGEST_TASK``。
    ingest_queue: str = "agent.ingest.task"
    #: 文档删除事件队列名，对应 Java ``MqConstants.Q_DOCUMENT_DELETED``。
    document_deleted_queue: str = "agent.document.deleted"
    #: 业务交换机（direct），对应 Java ``MqConstants.EXCHANGE``。
    exchange: str = "agent.direct"
    #: 死信交换机，对应 Java ``MqConstants.DLX``。声明解析队列时作为 ``x-dead-letter-exchange``。
    dead_letter_exchange: str = "agent.dlx"
    #: 死信路由键，对应 Java ``MqConstants.RK_INGEST_DEAD``。
    dead_letter_routing_key: str = "ingest.dead"

    # 重建索引后交给 Java 的全文长度上限，需与知识服务保持一致
    #: 回传 ``fullText`` 的最大字符数；Java 侧 ``maxContentChars`` 也会再截断一次。
    max_content_chars: int = 2_000_000

    @field_validator("register_ip")
    @classmethod
    def _resolve_register_ip(cls, value: str) -> str:
        """``auto`` 解析成本机地址；解析失败时退回 127.0.0.1（只影响多机部署，单机仍可用）。"""
        if value.strip().lower() != "auto":
            return value.strip()
        try:
            return socket.gethostbyname(socket.gethostname())
        except OSError:
            return "127.0.0.1"

    @property
    def instance_address(self) -> str:
        """本实例注册到 Nacos 的 ``ip:port``，Java 对账配置时用它标识是哪个实例。"""
        return f"{self.register_ip}:{self.register_port}"

    @property
    def index_dir(self) -> Path:
        """向量索引目录：``{data_dir}/index``。"""
        return self.data_dir / "index"

    def ensure_dirs(self) -> None:
        """创建数据目录与索引目录，已存在则跳过。"""
        self.data_dir.mkdir(parents=True, exist_ok=True)
        self.index_dir.mkdir(parents=True, exist_ok=True)

    @classmethod
    def settings_customise_sources(cls, settings_cls, init_settings, env_settings, dotenv_settings,
                                   file_secret_settings):
        """Nacos 排在环境变量和 ``.env`` 之后：部署环境注入的值（以及本机 ``.env`` 里的覆盖）总是优先。"""
        nacos = NacosConfigSource(settings_cls, (init_settings, env_settings, dotenv_settings))
        return init_settings, env_settings, dotenv_settings, nacos, file_secret_settings


#: 不允许从配置中心下发的字段：密钥、连接地址，以及 Nacos 连接本身（读配置之前就要用到）
_NACOS_DENY = frozenset({
    "internal_token", "rerank_api_key", "milvus_token", "rabbitmq_url", "milvus_uri",
    "register_ip", "register_port", "data_dir",
})


class NacosConfigSource(PydanticBaseSettingsSource):
    """从 Nacos 配置中心读取 ``zhiwei-ai.yaml``，作为介于 ``.env`` 与代码默认值之间的一层。

    Nacos 的地址、命名空间、开关本身来自更高优先级的来源（环境变量 / ``.env`` / 构造参数）。
    读取失败不阻断启动：记一条错误日志，退回环境变量与代码默认值——AI 服务的全部参数都有可用的默认值，
    而 Java 侧没有配置就不能连数据库，所以 Java 缺配置会直接启动失败，这里不会。
    """

    def __init__(self, settings_cls: type[BaseSettings], higher: tuple):
        super().__init__(settings_cls)
        self._higher = higher

    def get_field_value(self, field: FieldInfo, field_name: str) -> tuple[Any, str, bool]:
        # 整份配置在 __call__ 里一次读完，不按字段逐个取
        return None, field_name, False

    def _value(self, sources: dict, name: str) -> Any:
        if name in sources:
            return sources[name]
        return self.settings_cls.model_fields[name].default

    def __call__(self) -> dict[str, Any]:
        global NACOS_CONFIG_STATUS
        sources: dict[str, Any] = {}
        # 低优先级先放，高优先级覆盖：.env -> 环境变量 -> 构造参数
        for source in reversed(self._higher):
            sources.update(source())
        enabled = str(self._value(sources, "nacos_config_enabled")).strip().lower() in {"1", "true", "yes", "on"}
        if not enabled or str(self._value(sources, "nacos_enabled")).strip().lower() in {"0", "false", "no", "off"}:
            NACOS_CONFIG_STATUS = "disabled"
            return {}
        addr = str(self._value(sources, "nacos_server_addr")).strip().rstrip("/")
        namespace = str(self._value(sources, "nacos_namespace")).strip()
        group = str(self._value(sources, "nacos_group")).strip()
        data_id = str(self._value(sources, "nacos_config_data_id")).strip()
        where = f"{namespace or 'public'}/{data_id}"
        params = {"dataId": data_id, "group": group}
        if namespace:
            params["tenant"] = namespace
        try:
            # Nacos 开启鉴权时先用账号密码换 accessToken（没配账号时直接跳过）
            from app.services.nacos_auth import NacosAuth

            token = NacosAuth(addr, str(self._value(sources, "nacos_username")),
                              str(self._value(sources, "nacos_password"))).token_sync()
            if token:
                params["accessToken"] = token
            response = httpx.get(f"http://{addr}/nacos/v1/cs/configs", params=params, timeout=5.0)
        except httpx.HTTPError as exc:
            NACOS_CONFIG_STATUS = f"failed:{where}"
            logger.error("read nacos config %s from %s failed, fallback to env/defaults: %s", where, addr, exc)
            return {}
        if response.status_code == 404:
            NACOS_CONFIG_STATUS = f"missing:{where}"
            logger.error("nacos config %s not found, fallback to env/defaults (run deploy/nacos/import.sh)", where)
            return {}
        if response.status_code != 200:
            NACOS_CONFIG_STATUS = f"failed:{where}"
            logger.error("read nacos config %s failed: HTTP %s", where, response.status_code)
            return {}
        try:
            data = yaml.safe_load(response.text) or {}
        except yaml.YAMLError as exc:
            NACOS_CONFIG_STATUS = f"failed:{where}"
            logger.error("nacos config %s is not valid YAML, ignored: %s", where, exc)
            return {}
        if not isinstance(data, dict):
            NACOS_CONFIG_STATUS = f"failed:{where}"
            logger.error("nacos config %s must be a YAML mapping, ignored", where)
            return {}
        known = self.settings_cls.model_fields
        values: dict[str, Any] = {}
        for key, value in data.items():
            if key not in known or key.startswith("nacos_"):
                logger.warning("nacos config %s: unknown key %r ignored", where, key)
            elif key in _NACOS_DENY:
                logger.warning("nacos config %s: %r must come from environment, ignored", where, key)
            else:
                values[key] = value
        NACOS_CONFIG_STATUS = f"loaded:{where}:{len(values)}"
        logger.info("nacos config %s loaded: %s", where, sorted(values))
        return values


settings = Settings()
