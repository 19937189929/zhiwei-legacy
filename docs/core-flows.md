# 核心流程

## 文档进入知识库

```mermaid
sequenceDiagram
    participant U as 用户
    participant K as knowledge
    participant MQ as RabbitMQ
    participant AI as ai-service
    participant ES as Elasticsearch
    participant DB as MySQL

    U->>K: 上传文件
    K->>K: 白名单校验、内容去重、原文存 MinIO
    K->>DB: 插入 kb_document(PENDING) + 事务消息 ingest.task
    MQ->>AI: ingest.task
    AI->>K: 上报开始解析
    K->>DB: PENDING → PROCESSING
    AI->>K: 下载原文（内部 HTTP）
    AI->>AI: 抽取文本（扫描页 OCR）→ 版面清洗 → 按节切分 → 向量化
    AI-->>K: 逐阶段上报进度（列表进度条）
    AI->>AI: 写入 Milvus（向量 + BM25 全文，按知识库分区）
    AI->>K: 回调 READY + 全文 + 片段数
    K->>DB: 更新状态、片段数、索引时间
    K->>ES: 写入文档全文索引
    K->>MQ: notice
    MQ->>DB: 用户服务写站内信
```

- 任务消息只带 `documentId`，原文走内部下载接口，避免大文件塞满队列。
- 重试由 Java 控制：可重试的失败把文档置回 `PENDING`，投递到 30 秒 TTL 的重试队列，到期回到任务队列，累计失败 3 次落 `FAILED` 并通知用户；文件本身的问题（没有文字、需要密码）回调带 `retryable=false`，直接 `FAILED`。
- 加密 PDF：用户在文档列表填写打开密码后重新解析，密码加密存入 `kb_document.file_password`，只给 AI 服务解析用。
- 被拒绝的消息进入死信队列，由知识服务置为失败，前端不会永久停在"解析中"。
- 解析回调幂等：已 `READY` 的文档忽略重复回调；"开始解析"只在 `PENDING` 时生效。
- `PROCESSING` 超过 10 分钟没有结果，允许用户手动重试。
- READY 回调失败（例如文档已被删除）时，Python 先删除刚写入的向量再回报失败。
- 删除文档先软删并立即不可见，再异步清理：Milvus 由 ai-service 消费 `document.deleted`，ES 由 `IndexCleanupConsumer` 删除（失败经 30 秒延迟队列重试）；两边各有每小时一次的对账（ai-service 对账任务、`SearchIndexReconciler`）兜底漏删。

## 一次带引用的回答

```mermaid
sequenceDiagram
    participant B as 浏览器
    participant G as gateway
    participant C as chat
    participant AI as ai-service
    participant U as user

    B->>G: POST /api/chat/stream (JWT)
    G->>C: 注入 X-User-Id / X-Tenant-Id
    C->>C: 限流、并发舱壁、落用户消息
    C->>U: 预占 Token 额度（个人 / 部门 / 企业）
    C->>AI: 内部请求（含历史、知识库、模式）
    AI->>AI: 混合检索 → 工具循环 → 生成
    AI-->>C: SSE: step / token / citations / usage
    C-->>B: SSE 透传
    C->>C: 回答落库 + 事务消息 quota.settle（同一事务）
    C-->>B: done
    C-)U: 按实际消耗结算
```

- 浏览器的 `EventSource` 不支持 POST，前端用 `fetch` 读取 `ReadableStream` 自行解析 SSE。
- Java 在本地累积 token，客户端中途断开时仍能把已生成内容落库，标记为 `FAILED`。
- 失败或中断的回答不计费，预占释放；结算记录去重，同一条回答只记账一次。
- 收尾逻辑可能被流结束、超时、客户端断开等多个回调同时触发，用 CAS 保证只执行一次。
- Nginx 对该路径关闭 `proxy_buffering`，否则 token 会攒到最后一次性到达。

## Agent 决策

Python 侧一次请求分四段：

1. 有可检索的知识库就先用原问题检索：绑定了知识库只查那个库，没有绑定查可读的全部知识库（范围由 Java 算好下发）；
2. 工具与生成：在线时检索到的资料和工具一起交给生成回答的那次调用（原生函数调用），够用就直接流式回答，需要数据就调工具、回填结果后接着回答（最多 `maxSteps` 次，每个工具每轮只执行一次）；带工具的请求 10 秒没有输出时并行起快路径（关键词路由 + 不带工具生成），谁先出字用谁；
3. 离线时规划器按关键词调用工具，再从检索片段抽取回答；
4. 返回 usage，由 Java 记账。

| 工具 | 行为 |
| --- | --- |
| `knowledge_search` | 用新查询再次检索知识库 |
| `document_lookup` | 经知识服务的 ES 检索按标题或正文关键词查找文档 |
| `workspace_usage` | 当前用户近 N 天用量（对话服务） |
| `recent_conversations` | 最近的会话（对话服务） |
| `quota_status` | 当前额度（账号服务） |
| `unread_notifications` | 未读通知（账号服务） |
| `login_history` | 登录记录（账号服务） |
| `list_knowledge_bases` | 可访问的知识库概况（知识服务） |
| `document_status` | 按状态 / 关键词查文档解析状态（知识服务） |

服务商不支持函数调用（400 / 404 / 422）时退回"规划 + 生成"：规划器先 function calling，模型调用异常时退回离线的意图路由。限流（429）、超时直接报错，不回退重试。

## 混合检索

- Milvus 稠密向量与内置 BM25 两路召回 → 相关性闸门 → RRF 按排名融合 → 重排序 → 截到 top_k。RRF 不对两路分数做线性加权，避免量纲不同导致一路压倒另一路。
- 每个向量空间（本地哈希或具体嵌入模型）一个 Milvus 集合：向量一路只查当前企业所用空间的集合，BM25 查全部集合；换过模型的旧文档只走 BM25，重新解析后恢复语义检索。
- 读者不可见的密级文档在召回阶段按 `doc_id` 排除。
- 引用编号与送入模型的上下文顺序一一对应，前端点击 `[n]` 打开的就是模型看到的第 n 段原文。
