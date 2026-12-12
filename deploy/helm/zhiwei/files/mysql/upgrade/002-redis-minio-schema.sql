-- 知微 002：Redis 协作能力、MinIO 对象存储、对话质量反哺
--
-- 新环境由 init/01-schema.sql 直接建好，不需要执行本脚本。
-- 已有数据库按编号顺序执行；本脚本可重复执行（先判断列是否存在）。
--
-- 内容：
--   1. user_quota    增加 storage_limit_bytes / used_storage_bytes（存储配额）
--   2. kb_document   增加 bucket / object_etag / content_hash（对象存储 + 内容去重）
--                   与 cite_count / neg_count / last_cited_at（引用质量指标）
--   3. chat_conversation 增加 archived（知识库删除后归档会话）
--   4. 新增 sys_audit_login（登录审计）/ sys_export_quota（每日导出次数限制）

USE zhiwei_agent;

-- ---------- 1. 存储配额 ----------
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS
               WHERE TABLE_SCHEMA = 'zhiwei_agent' AND TABLE_NAME = 'user_quota'
                 AND COLUMN_NAME = 'storage_limit_bytes') = 0,
    'ALTER TABLE user_quota
       ADD COLUMN storage_limit_bytes BIGINT NOT NULL DEFAULT 104857600 COMMENT ''文档存储空间上限，单位字节，默认 100MB'',
       ADD COLUMN used_storage_bytes  BIGINT NOT NULL DEFAULT 0 COMMENT ''已占用存储字节数''',
    'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ---------- 2. 文档：对象存储字段 + 质量指标 ----------
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS
               WHERE TABLE_SCHEMA = 'zhiwei_agent' AND TABLE_NAME = 'kb_document'
                 AND COLUMN_NAME = 'bucket') = 0,
    'ALTER TABLE kb_document
       ADD COLUMN bucket VARCHAR(64) NOT NULL DEFAULT ''zhiwei'' COMMENT ''对象存储 bucket'' AFTER storage_path,
       ADD COLUMN object_etag VARCHAR(64) NULL COMMENT ''对象存储 ETag'' AFTER bucket,
       ADD COLUMN content_hash CHAR(64) NULL COMMENT ''原文 SHA-256，用于同库去重'' AFTER object_etag,
       ADD COLUMN cite_count INT NOT NULL DEFAULT 0 COMMENT ''被引用累计次数'' AFTER indexed_at,
       ADD COLUMN neg_count INT NOT NULL DEFAULT 0 COMMENT ''引用它却被点踩的累计次数'' AFTER cite_count,
       ADD COLUMN last_cited_at DATETIME NULL COMMENT ''最近被引用时间'' AFTER neg_count,
       ADD INDEX idx_doc_kb_hash (kb_id, content_hash),
       ADD INDEX idx_doc_quality (neg_count, cite_count)',
    'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ---------- 3. 会话归档 ----------
SET @sql = IF((SELECT COUNT(*) FROM information_schema.COLUMNS
               WHERE TABLE_SCHEMA = 'zhiwei_agent' AND TABLE_NAME = 'chat_conversation'
                 AND COLUMN_NAME = 'archived') = 0,
    'ALTER TABLE chat_conversation
       ADD COLUMN archived TINYINT NOT NULL DEFAULT 0 COMMENT ''1 表示绑定的知识库已删除，会话只读'' AFTER last_message_at',
    'SELECT 1');
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ---------- 4. 登录审计 ----------
CREATE TABLE IF NOT EXISTS sys_audit_login (
  id         BIGINT      NOT NULL COMMENT '主键，雪花 ID',
  user_id    BIGINT      NULL COMMENT '账号 ID，关联 sys_user.id；用户名不存在时为 NULL',
  username   VARCHAR(64) NOT NULL COMMENT '登录名快照；账号后续被删也能审计',
  success    TINYINT     NOT NULL COMMENT '1 成功，0 失败',
  reason     VARCHAR(120) NULL COMMENT '失败原因：密码错误 / 账号停用 / 已锁定 / 令牌刷新失败等',
  ip         VARCHAR(64) NULL COMMENT '客户端 IP，取网关写入的 X-Forwarded-For 首段',
  user_agent VARCHAR(255) NULL COMMENT 'User-Agent，截断到 255 字符',
  created_at DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '登录时间',
  PRIMARY KEY (id),
  KEY idx_login_user (user_id, created_at),
  KEY idx_login_time (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='登录审计';

-- ---------- 5. 导出次数限制（每日） ----------
-- 用一张小表记录"哪个管理员在哪个自然日发起了几次导出"，
-- 与 Redis 的计数互补：Redis 负责接口层的快速拒绝，这张表保证重启 / 丢缓存后仍能对账。
CREATE TABLE IF NOT EXISTS sys_export_quota (
  id         BIGINT   NOT NULL COMMENT '主键，雪花 ID',
  user_id    BIGINT   NOT NULL COMMENT '管理员 ID，关联 sys_user.id',
  stat_date  DATE     NOT NULL COMMENT '自然日',
  used_count INT      NOT NULL DEFAULT 0 COMMENT '当天已发起的导出次数',
  PRIMARY KEY (id),
  UNIQUE KEY uk_export_quota (user_id, stat_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='每日导出次数';
