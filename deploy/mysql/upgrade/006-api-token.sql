-- 知微 006：个人访问令牌（MCP 客户端接入）
--   Claude Desktop、Cursor 等 MCP 客户端一次配置长期使用，不适合 30 分钟过期的 JWT。
--   用户在个人中心生成令牌，库里只存 SHA-256 摘要；每次调用时 AI 服务经账号服务校验，
--   同时检查账号是否停用、企业是否到期，改密 / 被停用 / 被重置密码时全部吊销。
-- 可重复执行。

USE zhiwei_agent;

CREATE TABLE IF NOT EXISTS sys_api_token (
  id           BIGINT      NOT NULL COMMENT '主键，雪花 ID',
  tenant_id    BIGINT      NOT NULL COMMENT '所属租户；校验时没有租户上下文，所以不登记为租户表，按 user_id 查询',
  user_id      BIGINT      NOT NULL COMMENT '令牌所属用户，关联 sys_user.id；调用 MCP 工具时以他的身份和权限执行',
  name         VARCHAR(32) NOT NULL COMMENT '用户起的名字，如"Cursor 笔记本"，用于区分多个令牌',
  token_prefix VARCHAR(12) NOT NULL COMMENT '令牌原文的前 8 位，列表里展示，方便用户对上自己保存的令牌',
  token_hash   CHAR(64)    NOT NULL COMMENT '令牌原文的 SHA-256 十六进制摘要；原文只在创建时返回一次',
  expires_at   DATETIME    NULL     COMMENT '过期时间；NULL 表示永不过期',
  last_used_at DATETIME    NULL     COMMENT '最近一次使用时间，最多每分钟更新一次',
  revoked      TINYINT     NOT NULL DEFAULT 0 COMMENT '0 有效，1 已吊销（用户删除、改密、被停用、被重置密码时置 1）',
  created_at   DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (id),
  -- 每次 MCP 调用都按摘要查找
  UNIQUE KEY uk_api_token_hash (token_hash),
  -- 个人中心列表、按用户批量吊销
  KEY idx_api_token_user (user_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '个人访问令牌（MCP）';
