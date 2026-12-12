-- 知微 008：在运营后台配置模型服务（接口地址、API 密钥、向量模型）
--   原来模型地址和密钥只能写在部署的 .env 里，改完要重启 AI 服务；用中转站或换服务商时很不方便。
--   现在和提示词、模型名一起作为 Agent 配置的一部分保存为新版本，推送到全部 AI 实例后立即生效。
--   三列都允许为空：为空表示沿用部署环境变量（LLM_BASE_URL / LLM_API_KEY / EMBEDDING_MODEL）。
--   API 密钥只存密文（AES-256-GCM，密钥由部署的 INTERNAL_TOKEN 派生），数据库导出、备份里都看不到明文。
-- 可重复执行。

SET NAMES utf8mb4;
USE zhiwei_agent;

DROP PROCEDURE IF EXISTS zw_add_column;
DELIMITER $$
-- 列不存在才添加，保证脚本可重复执行
CREATE PROCEDURE zw_add_column(IN tbl VARCHAR(64), IN col VARCHAR(64), IN ddl TEXT)
BEGIN
  IF (SELECT COUNT(*) FROM information_schema.COLUMNS
      WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = tbl AND COLUMN_NAME = col) = 0 THEN
    SET @s = CONCAT('ALTER TABLE ', tbl, ' ADD COLUMN ', ddl);
    PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;
  END IF;
END$$
DELIMITER ;

CALL zw_add_column('agent_config', 'llm_base_url',
  'llm_base_url VARCHAR(500) NULL COMMENT ''OpenAI 兼容接口地址（含 /v1），可以是官方地址或中转站；NULL 表示沿用环境变量 LLM_BASE_URL'' AFTER model');
CALL zw_add_column('agent_config', 'llm_api_key',
  'llm_api_key VARCHAR(1024) NULL COMMENT ''API 密钥密文（v1:Base64(IV+密文+GCM 标签)），由 INTERNAL_TOKEN 派生的 AES-256 密钥加密；NULL 表示沿用环境变量 LLM_API_KEY'' AFTER llm_base_url');
CALL zw_add_column('agent_config', 'embedding_model',
  'embedding_model VARCHAR(100) NULL COMMENT ''向量模型名；NULL 表示沿用环境变量 EMBEDDING_MODEL。更换后已有文档需要重新切片才能用新模型做语义检索'' AFTER llm_api_key');

DROP PROCEDURE IF EXISTS zw_add_column;
