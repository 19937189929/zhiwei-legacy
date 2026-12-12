-- 知微 · 文档知识智能体平台
-- 所有 ID 使用应用侧雪花算法生成，因此不需要 AUTO_INCREMENT。
-- 生产环境请把密码与密钥交给 Nacos 加密配置，不要写进仓库。
-- 表之间只有逻辑外键（不建 FOREIGN KEY 约束）：各微服务独立读写自己的表，级联与一致性由应用层保证。
-- deleted 列由 MyBatis-Plus @TableLogic 维护，查询自动追加 deleted = 0。
--
-- 必须先 SET NAMES：MySQL 官方镜像执行初始化脚本时 mysql 客户端默认按 latin1 连接，
-- 不声明的话中文注释会被当成 latin1 再转成 utf8mb4 存进去（双重编码），DataGrip 等工具里看到的就是乱码。
-- 表里的数据不受影响（应用都用 utf8mb4 连接），只有建表语句里的 COMMENT 会坏。
SET NAMES utf8mb4;

CREATE DATABASE IF NOT EXISTS zhiwei_agent
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_0900_ai_ci;

USE zhiwei_agent;

-- 账号（zhiwei-user 读写）
CREATE TABLE IF NOT EXISTS sys_user (
  id            BIGINT       NOT NULL COMMENT '主键，雪花 ID；对外 JSON 以字符串输出，避免前端精度丢失',
  username      VARCHAR(64)  NOT NULL COMMENT '登录名，注册时校验为 4-32 位字母、数字或下划线，全局唯一',
  password_hash VARCHAR(100) NOT NULL COMMENT '密码的 BCrypt 摘要，不存明文，任何接口都不返回',
  nickname      VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '昵称，最多 20 个字符；注册时未填写则取 username，用于界面展示和 X-User-Name 请求头',
  email         VARCHAR(128) NULL COMMENT '邮箱，NULL 表示未填写',
  avatar        VARCHAR(255) NULL COMMENT '头像 URL，NULL 表示使用前端默认头像',
  role          VARCHAR(16)  NOT NULL DEFAULT 'USER' COMMENT '角色：USER 普通用户，ADMIN 运营管理员（网关据此放行 /api/admin/**）',
  status        TINYINT      NOT NULL DEFAULT 1 COMMENT '账号状态：1 正常，0 停用（停用后禁止登录）',
  last_login_at DATETIME     NULL COMMENT '最近一次登录成功时间，NULL 表示从未登录；用于统计近 30 天活跃用户',
  created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '注册时间，由 MyBatis-Plus 审计填充',
  updated_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后修改时间',
  deleted       TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除：0 有效，1 已删除',
  PRIMARY KEY (id),
  -- 登录按用户名查找；唯一约束防止并发注册出现重名
  UNIQUE KEY uk_sys_user_username (username),
  -- 运营后台用户列表按注册时间倒序分页，以及统计近 7 天新增用户
  KEY idx_sys_user_created (created_at),
  -- 统计近 30 天活跃用户（last_login_at >= ?）
  KEY idx_sys_user_last_login (last_login_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='账号';

-- 刷新令牌：只存摘要，支持主动吊销（zhiwei-user 读写）
CREATE TABLE IF NOT EXISTS sys_refresh_token (
  id         BIGINT      NOT NULL COMMENT '主键，雪花 ID',
  user_id    BIGINT      NOT NULL COMMENT '令牌所属用户，关联 sys_user.id',
  token_hash CHAR(64)    NOT NULL COMMENT '刷新令牌原文的 SHA-256 十六进制摘要；库被拖走也无法用摘要换取新令牌',
  expires_at DATETIME    NOT NULL COMMENT '过期时间，签发时间 + agent.jwt.refresh-ttl（默认 7 天）；过期 1 天后由定时任务物理删除',
  revoked    TINYINT     NOT NULL DEFAULT 0 COMMENT '吊销标记：0 有效，1 已吊销（刷新轮换、登出、改密时置 1）',
  created_at DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '签发时间',
  PRIMARY KEY (id),
  -- 刷新与登出时按摘要查找；唯一约束防止同一令牌重复入库
  UNIQUE KEY uk_refresh_hash (token_hash),
  -- 修改密码或停用账号时吊销该用户全部令牌（revokeAllOfUser）
  KEY idx_refresh_user (user_id),
  -- 定时清理过期令牌（DELETE ... WHERE expires_at < ?）
  KEY idx_refresh_expire (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='刷新令牌';

-- 月度配额（zhiwei-user 读写，zhiwei-chat 通过内部接口检查与扣减）
CREATE TABLE IF NOT EXISTS user_quota (
  id            BIGINT   NOT NULL COMMENT '主键，雪花 ID',
  user_id       BIGINT   NOT NULL COMMENT '所属用户，关联 sys_user.id；每个用户只有一行',
  period        CHAR(7)  NOT NULL COMMENT '已用量所属月份，格式 yyyy-MM；与当前月份不同时说明本月尚未扣减，读取时已用量按 0 计，下次扣减会重置',
  monthly_limit BIGINT   NOT NULL DEFAULT 200000 COMMENT '每月 Token 上限，单位 tokens；默认值取 agent.quota.default-monthly-tokens，可由运营调整',
  used_tokens   BIGINT   NOT NULL DEFAULT 0 COMMENT 'period 月内已消耗的 Token 数（输入 + 输出），单位 tokens',
  storage_limit_bytes BIGINT NOT NULL DEFAULT 104857600 COMMENT '文档存储空间上限，单位字节，默认 100MB；按"已上传且未删除的文档总大小"计算',
  used_storage_bytes  BIGINT NOT NULL DEFAULT 0 COMMENT '已占用的存储字节数；上传 +、删除 -，用 SQL 原子增减且不低于 0',
  updated_at    DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最近一次扣减或调整额度的时间',
  PRIMARY KEY (id),
  -- 按用户原子扣减（UPDATE ... WHERE user_id = ?）；唯一约束兜底并发初始化时重复插入
  UNIQUE KEY uk_quota_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='月度配额与存储配额';

-- 站内通知（zhiwei-user 消费 MQ 写入）
CREATE TABLE IF NOT EXISTS sys_notification (
  id         BIGINT       NOT NULL COMMENT '主键，雪花 ID',
  user_id    BIGINT       NOT NULL COMMENT '接收人，关联 sys_user.id；广播通知会展开为每人一行',
  type       VARCHAR(32)  NOT NULL COMMENT '通知分类，透传自 NoticeEvent.type；目前文档解析完成或失败使用 DOCUMENT',
  title      VARCHAR(160) NOT NULL COMMENT '通知标题',
  content    VARCHAR(1000) NOT NULL DEFAULT '' COMMENT '通知正文，纯文本',
  read_flag  TINYINT      NOT NULL DEFAULT 0 COMMENT '已读标记：0 未读，1 已读',
  created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '通知生成时间',
  updated_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后修改时间（标记已读时更新）',
  deleted    TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除：0 有效，1 已删除',
  PRIMARY KEY (id),
  -- 用户通知列表（未读在前、按时间倒序）与未读数轮询（user_id = ? AND read_flag = 0）
  KEY idx_notice_user (user_id, read_flag, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='站内通知';

-- 知识库（zhiwei-knowledge 读写）
CREATE TABLE IF NOT EXISTS knowledge_base (
  id             BIGINT       NOT NULL COMMENT '主键，雪花 ID',
  owner_id       BIGINT       NOT NULL COMMENT '创建者，关联 sys_user.id；只有创建者可读写该知识库',
  name           VARCHAR(80)  NOT NULL COMMENT '知识库名称，接口层限制最多 60 个字符',
  description    VARCHAR(500) NULL COMMENT '描述，NULL 表示未填写',
  document_count INT          NOT NULL DEFAULT 0 COMMENT '未删除文档数的冗余计数，上传 +1、删除 -1，用 SQL 原子增减且不低于 0',
  created_at     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  updated_at     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后修改时间',
  deleted        TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除：0 有效，1 已删除',
  PRIMARY KEY (id),
  -- 列出某个用户自己的知识库（owner_id = ? AND deleted = 0）
  KEY idx_kb_owner (owner_id, deleted)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='知识库';

-- 文档（zhiwei-knowledge 读写；ai-service 只通过内部接口回传解析结果，不直接改表）
CREATE TABLE IF NOT EXISTS kb_document (
  id            BIGINT       NOT NULL COMMENT '主键，雪花 ID；也是 ES 文档 ID、解析侧车文件名（{id}.txt）和向量库中的文档标识',
  kb_id         BIGINT       NOT NULL COMMENT '所属知识库，关联 knowledge_base.id',
  owner_id      BIGINT       NOT NULL COMMENT '上传者，关联 sys_user.id；冗余存储以便按用户鉴权和列表查询时不再回查知识库',
  title         VARCHAR(200) NOT NULL COMMENT '展示标题，默认取原始文件名去掉扩展名',
  file_name     VARCHAR(255) NOT NULL COMMENT '用户上传时的原始文件名，下载时作为文件名返回',
  file_type     VARCHAR(20)  NOT NULL COMMENT '小写扩展名：pdf / docx / md / txt',
  file_size     BIGINT       NOT NULL DEFAULT 0 COMMENT '原始文件大小，单位字节',
  storage_path  VARCHAR(500) NOT NULL COMMENT '原文件在对象存储中的键，格式 uploads/yyyyMM/{uuid}.{ext}；不使用用户文件名，防止路径穿越',
  bucket        VARCHAR(64)  NOT NULL DEFAULT 'zhiwei' COMMENT '对象存储 bucket；迁移到其他 bucket 时保留旧值以便回溯',
  object_etag   VARCHAR(64)  NULL COMMENT '对象存储返回的 ETag（通常是 MD5），用于校验文件完整性与判断内容是否变化',
  content_hash  CHAR(64)     NULL COMMENT '原文 SHA-256 摘要，同一知识库内去重：内容完全相同的文档只解析一次',
  status        VARCHAR(20)  NOT NULL DEFAULT 'PENDING' COMMENT '解析状态：PENDING 排队，PROCESSING 解析中，READY 可检索，FAILED 失败，SUPERSEDED 已被新版本取代',
  chunk_count   INT          NOT NULL DEFAULT 0 COMMENT 'ai-service 切分并写入向量库的片段数，READY 前为 0',
  char_count    INT          NOT NULL DEFAULT 0 COMMENT '抽取出的全文字符数（超过上限时按截断后计），READY 前为 0',
  attempts      INT          NOT NULL DEFAULT 0 COMMENT '已失败的解析次数，达到 3 次（MqConstants.MAX_INGEST_ATTEMPTS）后不再自动重试；用户手动重试时清零',
  error_message VARCHAR(1000) NULL COMMENT '最近一次失败原因，NULL 表示无错误；解析成功后清空',
  indexed_at    DATETIME     NULL COMMENT '最近一次解析成功并写入索引的时间，NULL 表示从未成功',
  cite_count    INT          NOT NULL DEFAULT 0 COMMENT '被回答引用的累计次数（引用统计事件累加，Redis 批量刷入）',
  neg_count     INT          NOT NULL DEFAULT 0 COMMENT '引用它的回答被点踩的累计次数；与 cite_count 一起算差评率',
  last_cited_at DATETIME     NULL COMMENT '最近一次被引用的时间，NULL 表示从未被引用',
  created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '上传时间',
  updated_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后修改时间（状态变更时更新）',
  deleted       TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除：0 有效，1 已删除（删除时同步清理文件、ES 和向量）',
  PRIMARY KEY (id),
  -- 知识库内文档列表，按上传时间排序分页
  KEY idx_doc_kb (kb_id, deleted, created_at),
  -- 用户维度的文档列表与归属校验
  KEY idx_doc_owner (owner_id, deleted),
  -- 运营后台按状态筛选文档、统计 READY / FAILED 数量
  KEY idx_doc_status (status),
  -- 同一知识库内相同内容只保留一份（content_hash 为 NULL 的旧数据不受约束）
  KEY idx_doc_kb_hash (kb_id, content_hash),
  -- 运营按"被引用多 / 差评多"排序，找出需要修订的文档
  KEY idx_doc_quality (neg_count, cite_count)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='文档';

-- 对话（zhiwei-chat 读写）
CREATE TABLE IF NOT EXISTS chat_conversation (
  id              BIGINT       NOT NULL COMMENT '主键，雪花 ID',
  user_id         BIGINT       NOT NULL COMMENT '会话所属用户，关联 sys_user.id',
  kb_id           BIGINT       NULL COMMENT '绑定的知识库，关联 knowledge_base.id；NULL 表示通用对话，不检索知识库',
  title           VARCHAR(120) NOT NULL COMMENT '会话标题，默认取首个问题前 30 字，用户可改名（最多 80 字）',
  mode            VARCHAR(20)  NOT NULL DEFAULT 'QA' COMMENT '对话模式：QA 知识问答，ANALYZE 分析，REPORT 报告；决定 ai-service 使用的提示词和工具',
  message_count   INT          NOT NULL DEFAULT 0 COMMENT '会话内消息条数，每轮问答 +2（用户消息 + 助手消息），SQL 原子累加',
  last_message_at BIGINT       NOT NULL DEFAULT 0 COMMENT '最后一条消息时间，毫秒时间戳，用于会话列表排序',
  archived        TINYINT      NOT NULL DEFAULT 0 COMMENT '归档标记：1 表示绑定的知识库已被删除，会话只读；用户仍可查看历史，但不能继续提问',
  created_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间；看板按天统计新建会话数',
  updated_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后修改时间',
  deleted         TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除：0 有效，1 已删除',
  PRIMARY KEY (id),
  -- 用户会话列表，按最后消息时间倒序
  KEY idx_conv_user (user_id, deleted, last_message_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='对话';

-- 消息（zhiwei-chat 读写）
CREATE TABLE IF NOT EXISTS chat_message (
  id              BIGINT      NOT NULL COMMENT '主键，雪花 ID；单调递增，同一秒内的消息也按 ID 判断先后',
  conversation_id BIGINT      NOT NULL COMMENT '所属会话，关联 chat_conversation.id',
  user_id         BIGINT      NOT NULL COMMENT '会话所属用户，关联 sys_user.id；助手消息也记该用户，便于按用户鉴权',
  role            VARCHAR(16) NOT NULL COMMENT '发送方：USER 用户提问，ASSISTANT 助手回答',
  content         LONGTEXT    NULL COMMENT '消息正文（Markdown）；助手消息在流式生成期间为空串，结束后一次性写入完整内容',
  status          VARCHAR(20) NOT NULL DEFAULT 'DONE' COMMENT '消息状态：STREAMING 生成中，DONE 完成，FAILED 失败；用户消息恒为 DONE',
  citations       LONGTEXT    NULL COMMENT '引用片段 JSON 数组，元素为 {documentId, title, snippet, score}；NULL 表示无引用',
  tokens_in       BIGINT      NOT NULL DEFAULT 0 COMMENT '本次生成的输入 Token 数（提示词 + 检索上下文），单位 tokens；用户消息为 0',
  tokens_out      BIGINT      NOT NULL DEFAULT 0 COMMENT '本次生成的输出 Token 数，单位 tokens；用户消息为 0',
  latency_ms      BIGINT      NOT NULL DEFAULT 0 COMMENT '生成耗时，单位毫秒，由 ai-service 统计回传；用户消息为 0',
  model           VARCHAR(80) NULL COMMENT '生成所用的模型名，NULL 表示用户消息或未拿到模型信息',
  error_message   VARCHAR(1000) NULL COMMENT '失败原因（客户端断开、超时、上游异常等），仅 status = FAILED 时有值',
  created_at      DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  updated_at      DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后修改时间（流式结束落库时更新）',
  deleted         TINYINT     NOT NULL DEFAULT 0 COMMENT '逻辑删除：0 有效，1 已删除',
  PRIMARY KEY (id),
  -- 按会话加载历史消息
  KEY idx_msg_conv (conversation_id, created_at),
  -- 按用户查询消息
  KEY idx_msg_user (user_id, created_at),
  -- 统计已完成助手消息的平均耗时、失败率
  KEY idx_msg_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='对话消息';

-- 反馈：一条消息保留一条反馈，重复提交做更新（zhiwei-chat 读写，运营后台经内部接口处理）
CREATE TABLE IF NOT EXISTS chat_feedback (
  id              BIGINT       NOT NULL COMMENT '主键，雪花 ID',
  message_id      BIGINT       NOT NULL COMMENT '被评价的助手消息，关联 chat_message.id',
  conversation_id BIGINT       NOT NULL COMMENT '消息所属会话，关联 chat_conversation.id',
  user_id         BIGINT       NOT NULL COMMENT '评价人，关联 sys_user.id',
  username        VARCHAR(64)  NULL COMMENT '评价人展示名快照（优先昵称），运营列表无需回查用户服务',
  question        VARCHAR(1000) NULL COMMENT '对应用户提问的快照，截断到 500 字；原消息删除后仍可判断上下文',
  answer_preview  VARCHAR(1000) NULL COMMENT '助手回答前 300 字快照',
  rating          TINYINT      NOT NULL COMMENT '评价：1 有用，-1 无用',
  comment         VARCHAR(500) NULL COMMENT '用户补充说明，NULL 或空串表示未填写',
  handled         TINYINT      NOT NULL DEFAULT 0 COMMENT '运营处理状态：0 待处理，1 已处理；用户重新评价时重置为 0',
  handle_note     VARCHAR(500) NULL COMMENT '运营处理备注',
  handled_by      BIGINT       NULL COMMENT '处理人，关联 sys_user.id；NULL 表示未处理',
  created_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '首次提交反馈的时间',
  handled_at      DATETIME     NULL COMMENT '处理时间，NULL 表示未处理',
  PRIMARY KEY (id),
  -- 一条消息只保留一条反馈；重复评价走更新
  UNIQUE KEY uk_feedback_message (message_id),
  -- 运营后台按处理状态筛选并按提交时间倒序分页
  KEY idx_feedback_handled (handled, created_at),
  -- 看板统计差评数（rating = -1）
  KEY idx_feedback_rating (rating)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='答案反馈';

-- 按天用量，看板只查这张表（zhiwei-chat 每轮对话结束 upsert）
CREATE TABLE IF NOT EXISTS chat_usage_daily (
  id         BIGINT   NOT NULL COMMENT '主键，雪花 ID；upsert 命中已有行时新生成的 ID 被丢弃',
  stat_date  DATE     NOT NULL COMMENT '统计日期，按服务器时区的自然日',
  user_id    BIGINT   NOT NULL COMMENT '用户，关联 sys_user.id',
  messages   BIGINT   NOT NULL DEFAULT 0 COMMENT '当天成功完成的问答轮数（每条完成的助手回复 +1）',
  tokens_in  BIGINT   NOT NULL DEFAULT 0 COMMENT '当天输入 Token 累计，单位 tokens',
  tokens_out BIGINT   NOT NULL DEFAULT 0 COMMENT '当天输出 Token 累计，单位 tokens',
  PRIMARY KEY (id),
  -- upsert 的冲突键：同一用户同一天只有一行，ON DUPLICATE KEY UPDATE 累加
  UNIQUE KEY uk_usage_user_date (stat_date, user_id),
  -- 看板按日期范围汇总（stat_date >= ?）
  KEY idx_usage_date (stat_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='按天用量';

-- Agent 配置版本（zhiwei-admin 读写，保存后推送给 ai-service）
CREATE TABLE IF NOT EXISTS agent_config (
  id            BIGINT       NOT NULL COMMENT '主键，雪花 ID',
  version       INT          NOT NULL COMMENT '配置版本号，从 1 开始每次保存 +1；生效配置取 version 最大的一行',
  system_prompt TEXT         NOT NULL COMMENT 'Agent 系统提示词',
  model         VARCHAR(80)  NOT NULL COMMENT '调用的大模型名称',
  temperature   DECIMAL(3,2) NOT NULL DEFAULT 0.30 COMMENT '采样温度，取值 0-2，越大回答越发散',
  top_p         DECIMAL(3,2) NOT NULL DEFAULT 0.90 COMMENT '核采样阈值，取值 0-1',
  max_steps     INT          NOT NULL DEFAULT 4 COMMENT 'Agent 单轮回答内最多的工具调用步数，取值 1-10',
  top_k         INT          NOT NULL DEFAULT 6 COMMENT '知识检索返回的片段数，取值 1-20',
  enabled_tools VARCHAR(255) NOT NULL DEFAULT 'knowledge_search,workspace_usage' COMMENT '启用的工具名，逗号分隔；可选 knowledge_search、document_lookup、workspace_usage、quota_status、list_knowledge_bases、document_status、recent_conversations、unread_notifications、login_history',
  updated_by    BIGINT       NULL COMMENT '保存该版本的管理员，关联 sys_user.id；NULL 表示系统初始化',
  created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '该版本的保存时间',
  PRIMARY KEY (id),
  -- 取最新版本（ORDER BY version DESC LIMIT 1）与历史版本列表；唯一约束防止并发保存得到相同版本号
  UNIQUE KEY uk_agent_version (version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='Agent 配置版本';

-- 管理端操作审计（zhiwei-admin 的 @AuditLog 切面写入，只记写操作）
CREATE TABLE IF NOT EXISTS sys_operation_log (
  id            BIGINT       NOT NULL COMMENT '主键，雪花 ID',
  operator_id   BIGINT       NULL COMMENT '操作人，关联 sys_user.id；NULL 表示无登录上下文（系统触发）',
  operator_name VARCHAR(64)  NULL COMMENT '操作人展示名快照（优先昵称），无登录上下文时为 system',
  action        VARCHAR(80)  NOT NULL COMMENT '操作名称，取 @AuditLog 注解值，例如“调整用户”“全量重建索引”',
  target        VARCHAR(255) NULL COMMENT '操作的请求 URI',
  detail        VARCHAR(1000) NULL COMMENT '方法名与参数的字符串形式，截断到 1000 字',
  ip            VARCHAR(64)  NULL COMMENT '客户端 IP，优先取 X-Forwarded-For 的第一个地址',
  created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '操作时间',
  PRIMARY KEY (id),
  -- 审计日志按时间倒序分页
  KEY idx_oplog_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='操作审计';

-- 异步导出任务（zhiwei-admin 落任务并投递 MQ，消费端生成文件）
CREATE TABLE IF NOT EXISTS export_task (
  id            BIGINT      NOT NULL COMMENT '主键，雪花 ID；同时作为 MQ 消息中的 taskId',
  user_id       BIGINT      NOT NULL COMMENT '发起导出的管理员，关联 sys_user.id',
  type          VARCHAR(32) NOT NULL COMMENT '导出类型，目前只有 USAGE（按天用量明细 CSV）',
  params        VARCHAR(500) NOT NULL COMMENT '导出参数 JSON，USAGE 为 {"start":"yyyy-MM-dd","end":"yyyy-MM-dd"}',
  status        VARCHAR(20) NOT NULL DEFAULT 'PENDING' COMMENT '任务状态：PENDING 排队，RUNNING 生成中，DONE 完成，FAILED 失败；消费端只处理 PENDING，重复投递不会重复生成',
  file_path     VARCHAR(500) NULL COMMENT '生成的文件路径，仅 DONE 时有值',
  error_message VARCHAR(500) NULL COMMENT '失败原因，仅 FAILED 时有值',
  created_at    DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '任务创建时间',
  finished_at   DATETIME    NULL COMMENT '任务结束时间（DONE 或 FAILED），NULL 表示未结束',
  PRIMARY KEY (id),
  -- 导出任务列表按创建时间倒序分页
  KEY idx_export_created (created_at),
  -- 按状态筛选任务
  KEY idx_export_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='导出任务';
