# 架构

## 总览

```mermaid
flowchart LR
    B[Browser] --> N[Nginx / Vite]
    N --> G[zhiwei-gateway :8090]
    N -->|/mcp| AI

    G --> U[zhiwei-user :8081]
    G --> K[zhiwei-knowledge :8082]
    G --> C[zhiwei-chat :8083]
    G --> A[zhiwei-admin :8085]

    C -->|HTTP + SSE| AI[ai-service :8000]
    AI -->|原文下载 / 解析回调 / 工具| K
    AI -->|工具| C
    AI -->|工具| U
    AI -->|按企业拉取 Agent 配置| A

    K -->|ingest.task / document.deleted| MQ[(RabbitMQ)]
    MQ --> AI
    K --> ES[(Elasticsearch)]
    K --> S3[(MinIO / S3)]
    A --> S3
    AI --> MV[(Milvus)]

    U & K & C & A & G --> R[(Redis)]
    U & K & C & A --> DB[(MySQL)]
    U & K & C & A & G & AI -.注册发现 / 配置.-> Nacos[(Nacos)]
```

Java 负责账号、组织权限、知识库、会话与运营；Python 负责文档解析、检索与 Agent 推理，不直接读写业务库，所有状态变更都经 Java 的内部接口完成。

## 服务职责

| 模块 | 端口 | 职责 |
| --- | --- | --- |
| `zhiwei-gateway` | 8090 | 路由、JWT 验签、令牌吊销与企业停用检查、身份透传、IP 限流、熔断与舱壁、剥离伪造头 |
| `zhiwei-user` | 8081 | 账号、令牌轮换与吊销、个人访问令牌；租户、部门、角色、菜单、授权快照；三级 Token 额度与存储额度；站内通知、登录审计 |
| `zhiwei-knowledge` | 8082 | 知识库与共享、文档元数据、MinIO 存储、上传去重、解析调度与进度、密级 / 版本 / 有效期、ES 检索与对账、引用质量统计、修订任务、知识缺口 |
| `zhiwei-chat` | 8083 | 会话、消息、SSE 转发、额度预占与结算、用量记账、反馈、归档级联 |
| `zhiwei-admin` | 8085 | 运营 BFF：看板聚合、按企业的 Agent 配置（含模型服务，保存后通知 AI 实例刷新）、反馈处置、导出、知识质量、操作审计 |
| `ai-service` | 8000 | 文档抽取（含 OCR）、结构感知切分、向量化、混合检索与重排、Agent、流式生成、MCP Server |
| `frontend` | 5173 / 80 | 用户工作台与企业控制台 |

公共模块：

| 模块 | 内容 |
| --- | --- |
| `zhiwei-common` | 统一响应、错误码、业务异常、JWT、用户与租户上下文、并发工具、MQ 事件与枚举 |
| `zhiwei-common-redis` | key 规范、分布式锁、CacheClient（穿透 / 击穿 / 雪崩）、Lua 令牌桶、布隆过滤器 |
| `zhiwei-common-storage` | MinIO/S3 门面、bucket 初始化、对象键规范、预签名 URL |
| `zhiwei-common-web` | 全局异常处理、内部接口鉴权、请求 ID、用户上下文拦截器、OpenAPI 分组 |
| `zhiwei-common-db` | MyBatis-Plus 租户行改写、分页 / 防全表更新插件、审计字段自动填充 |
| `zhiwei-common-security` | `@RequirePermission` 切面、授权快照（Redis + 版本号）、数据范围过滤条件 |
| `zhiwei-common-outbox` | 事务消息表（发件箱）：业务数据与待发消息同事务落库，后台中继投递；消费幂等 `ConsumerIdempotency` |
| `zhiwei-api` | 跨服务 DTO、Feign 客户端、内部调用的统一请求头与超时 |

## 账号与信任链

- 浏览器只持有 access token（30 分钟）和 HttpOnly 的 refresh token（7 天）。
- 网关校验 JWT 后删除外部传入的 `X-User-*`、`X-Tenant-Id` 与 `X-Internal-Token`，再写入可信身份；一次 MGET 同时检查令牌吊销与企业停用。
- 网关拒绝 `/internal/**`；业务服务的内部接口仍用 `X-Internal-Token` 独立校验（常量时间比较），避免端口直连绕过网关。
- 刷新令牌只保存 SHA-256 摘要，每次刷新轮换，同一令牌只能使用一次；改密、停用、改角色时全部吊销。
- 功能权限由各服务 `@RequirePermission` 校验，数据权限由 XML 动态条件实现，规则见 [多租户与权限设计](tenant-rbac-design.md)。

## 接口路由

浏览器请求经 Nginx 进入网关 `http://127.0.0.1:8090`：

| 路径前缀 | 服务 |
| --- | --- |
| `/api/auth/**`、`/api/users/**`、`/api/quota/**`、`/api/notifications/**`、`/api/system/**` | 账号服务 |
| `/api/knowledge/**` | 知识服务 |
| `/api/chat/**`、`/api/conversations/**`、`/api/feedback/**`、`/api/usage/**` | 对话服务（`/api/chat/stream` 单独路由，不套熔断） |
| `/api/admin/**` | 运营服务 |

`/mcp` 由 Nginx 直接转发到 ai-service，用个人访问令牌鉴权。

### 对话 SSE 事件

`POST /api/chat/stream` 返回 `text/event-stream`：

| 事件 | 来源 | 内容 |
| --- | --- | --- |
| `meta` | Java | 会话 ID、消息 ID、模式、标题 |
| `step` | Python | 检索 / 工具 / 生成阶段与状态 |
| `token` | Python | `{"delta": "..."}` |
| `citations` | Python | 引用数组 |
| `usage` | Python | `tokensIn`、`tokensOut`、`latencyMs`、`model` |
| `done` | Java | 落库完成 |
| `error` | Java / Python | 失败原因 |

## 数据表

| 域 | 表 |
| --- | --- |
| 租户与权限 | `sys_tenant`、`sys_dept`、`sys_role`、`sys_menu`、`sys_user_role`、`sys_role_menu`、`sys_role_dept` |
| 账号与额度 | `sys_user`、`sys_refresh_token`、`sys_api_token`、`user_quota`、`sys_dept_quota`、`sys_dept_usage`、`sys_tenant_usage`、`sys_quota_settlement`、`sys_notification`、`sys_audit_login` |
| 知识 | `knowledge_base`、`kb_document`、`kb_revision_task`、`kb_gap_question` |
| 对话 | `chat_conversation`、`chat_message`、`chat_feedback`、`chat_usage_daily` |
| 运营 | `agent_config`、`export_task`、`sys_export_quota`、`sys_operation_log` |
| 公共 | `sys_outbox_message`（事务消息表） |

DDL 在 [`deploy/mysql/init/01-schema.sql`](../deploy/mysql/init/01-schema.sql)，每个字段和索引都有注释；增量变更在 [`deploy/mysql/upgrade/`](../deploy/mysql/upgrade/)。

## 消息拓扑与定时任务

主交换机 `agent.direct`（direct），死信交换机 `agent.dlx`，消费失败交换机 `agent.failed`（topic）。

| 路由键 | 队列 | 生产 → 消费 | 用途 |
| --- | --- | --- | --- |
| `ingest.task` | `agent.ingest.task` | 知识 → AI | 解析任务（被拒的进死信） |
| `ingest.retry` | `agent.ingest.retry` | 知识 → 无消费者 | 30 秒 TTL 后回到 `ingest.task` |
| `ingest.dead`（dlx） | `agent.ingest.dead` | Broker → 知识 | 置为 FAILED |
| `document.deleted` | `agent.document.deleted` | 知识 → AI | 删除向量 |
| `document.deleted` / `index.cleanup` | `agent.knowledge.index-cleanup` | 知识 → 知识 | 删除 ES 全文索引（`index.cleanup` 是延迟重试回来的消息） |
| `index.cleanup.retry` | `agent.knowledge.index-cleanup.retry` | 知识 → 无消费者 | 30 秒 TTL 后以 `index.cleanup` 回到清理队列 |
| `knowledge.base.deleted` | `agent.chat.kb-deleted` | 知识 → 对话 | 归档会话 |
| `knowledge.citation` | `agent.knowledge.citation` | 对话 → 知识 | 引用 / 差评统计 |
| `knowledge.gap` | `agent.knowledge.gap` | 对话 → 知识 | 知识缺口 |
| `directory.changed` | `agent.knowledge.directory` | 账号 → 知识 | 同步冗余名称 |
| `quota.settle` | `agent.user.quota-settle` | 对话 → 账号 | 额度结算 |
| `notice` | `agent.notice` | 知识 / 对话 / 账号 → 账号 | 站内信 |
| `operation.log` | `agent.admin.operation-log` | 账号 / 知识 / 对话 → 运营 | 操作审计 |
| `export.task` | `agent.export.task` | 运营 → 运营 | 异步导出 |

Java 发出的消息全部经过 outbox。消费失败本地重试 4 次后进 `agent.consumer.failed` 留存。

### 定时任务

| 服务 | 任务 | 频率 | 作用 |
| --- | --- | --- | --- |
| 账号 | `TenantService.scheduledSync` | 每 10 分钟 | 企业停用 / 到期状态同步到 Redis |
| 账号 | `RefreshTokenCleaner` | 每天 03:17 | 清过期刷新令牌 |
| 知识 | `DocStatFlushJob.flush` | 约每 30 秒 | 引用统计刷库 |
| 知识 | `RevisionTaskJobs.hourly` / `daily` | 每小时 / 每天 08:17 | 差评、到期扫描与超期升级 |
| 知识 | `KnowledgeBloomFilters.nightlyRebuild` | 每天 04:23 | 重建布隆过滤器 |
| 知识 | `SearchIndexReconciler.scheduled` | 每小时 47 分 | ES 全文索引与 MySQL 对账，清理残留索引 |
| 对话 | `StaleStreamSweeper` | 每 5 分钟 | 中断的回答置 FAILED |
| 所有 Java 服务 | `OutboxRelay.relay` / `cleanup` | 每 3 秒 / 每天 03:41 | 补投 / 清理事务消息 |
| AI | 对账 | 每小时 | 检索库与 Java 对账 |

需要单实例执行的任务都加分布式锁；所有时间点刻意避开整点，错开同时触发的高峰。

## Redis 使用地图

| Key | 结构 | 写入方 | 读方 | 用途与过期 |
| --- | --- | --- | --- | --- |
| `zw:rl:{scope}:{id}` | HASH | 网关 / 对话 / 登录 | 同左 | Lua 令牌桶，按 IP / 用户 / 用户名；空闲 TTL |
| `zw:auth:revoked:{userId}` | STRING | user | gateway | 令牌吊销时间点，TTL = access-ttl + 1 分钟 |
| `zw:auth:login-fail:{tenantId}:{username}` | STRING | user | user | 连续失败计数，15 分钟窗口 |
| `zw:auth:login-lock:{tenantId}:{username}` | STRING | user | user | 账号锁定 10 分钟 |
| `zw:auth:authz:{schema}:{userId}` | STRING(JSON) | user | 各服务 | 授权快照 30 分钟 |
| `zw:auth:ver:{tenantId}` | STRING | user | 各服务 | 租户权限版本号，不过期，权限变更时 INCR |
| `zw:tenant:disabled:{tenantId}` | STRING | user | gateway | 企业停用 / 到期标记 |
| `zw:quota:rsv:{userId}`、`zw:quota:rsv:dept:{deptId}`、`zw:quota:rsv:tenant:{tenantId}` | HASH | user | user | 个人 / 部门 / 企业 Token 预占，单条 2 分钟过期，Lua 清理 |
| `zw:quota:alert:...` | STRING | user | user | 80% / 100% 额度提醒去重，每月每阈值一次 |
| `zw:notice:unread:{userId}` | STRING | user | user | 未读数缓存 30 秒，写操作删除 |
| `zw:kb:summary:{kbId}` | STRING(JSON) | knowledge | chat/admin | 知识库摘要 2 分钟，文档状态变化失效 |
| `zw:doc:progress:{documentId}` | HASH | knowledge | knowledge | 解析进度，15 分钟，回调到达时删除 |
| `zw:doc:stat:delta` | HASH | knowledge | knowledge | 引用 / 差评增量，30 秒批量刷库（RENAME 隔离） |
| `zw:doc:stat:last-cited` | HASH | knowledge | knowledge | 最近引用时间，刷库后清理 |
| `zw:doc:hot:{tenantId}:yyyyMMdd` | ZSET | knowledge | admin | 每日热度，保留 8 天 |
| `zw:doc:hot:union:{tenantId}:{days}` | ZSET | knowledge | admin | 多天合并结果，60 秒 |
| `zw:mq:dedup:{consumer}:{id}` | STRING | 各消费者 | 同左 | 消息幂等，1 天 |
| `zw:admin:dashboard:{tenantId}` | STRING(JSON) | admin | admin | 看板聚合 30 秒 |
| `zw:export:quota:{userId}:{date}` | STRING | admin | admin | 当日导出次数，当天过期 |
| `zw:bloom:{name}` | STRING(bitmap) | knowledge | knowledge | 知识库 / 文档 ID 布隆过滤器，启动时构建、定时重建 |
| `zw:lock:{name}` | STRING | 各服务 | 各服务 | 分布式锁 `SET NX PX` + Lua 解锁 |

## 对象存储约定

- 单桶（默认 `zhiwei`），启动时自动创建；
- `uploads/yyyyMM/{uuid}.{ext}` 原文；`extracted/{documentId}.txt` 解析全文；`exports/{taskId}.csv` 导出报表；
- 对象键全部服务端生成，不使用用户文件名；
- 用户下载与导出下载都签发 10 分钟预签名 URL，经 Nginx 的 `/zhiwei/` 转发到 MinIO，文件不经过 Java。

## 跨服务业务闭环

```mermaid
flowchart LR
    U[用户点踩] --> C[chat: FeedbackService]
    C -- CitationEvent NEGATIVE --> MQ[(agent.knowledge.citation)]
    MQ --> K[knowledge: CitationStatsConsumer]
    K -- Redis 计数 --> R[(Redis)]
    R -- 30s 批量刷库 --> DB[(kb_document.cite_count/neg_count)]
    DB --> A[admin: /api/admin/knowledge/quality]
    DB --> T[修订任务]
```

- 对话：chat 向 user 预占 Token → 回答落库与 `quota.settle` 事务消息同一事务 → user 结算（结算记录去重，恰好一次）。
- 知识库没有覆盖的问题：chat 发 `knowledge.gap` → knowledge 聚合为知识缺口。
- 知识库删除：`knowledge.base.deleted` → chat 归档会话并通知用户。
- 上传：knowledge 向 user 预占存储额度；删除文档时释放。
