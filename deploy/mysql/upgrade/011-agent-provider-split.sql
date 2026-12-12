-- 知微 011：Agent 配置的模型服务拆成"对话"和"向量"两部分，并可选择对话接口协议
--   llm_wire_api：chat（Chat Completions，兼容面最广）或 responses（OpenAI Responses，Codex 走的接口）。
--     很多中转站的 Codex 通道只有 Responses 快，实测同一中转站、同一模型首字从十几秒降到约 2 秒。
--   embedding_base_url / embedding_api_key：向量接口可以单独接到别处（中转站常常不提供向量接口，
--     可以用阿里云百炼、硅基流动或本机 Ollama）。地址为 NULL 表示和对话用同一个服务；
--     单独填了地址时只用单独的密钥（可以为空，例如 Ollama），不会把对话的密钥发给另一家服务。
--   向量密钥与对话密钥一样只存密文。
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

CALL zw_add_column('agent_config', 'llm_wire_api',
  'llm_wire_api VARCHAR(16) NOT NULL DEFAULT ''chat'' COMMENT ''对话接口协议：chat = Chat Completions，responses = OpenAI Responses'' AFTER llm_api_key');
CALL zw_add_column('agent_config', 'embedding_base_url',
  'embedding_base_url VARCHAR(500) NULL COMMENT ''向量接口地址（含 /v1）；NULL 表示和对话用同一个服务'' AFTER embedding_model');
CALL zw_add_column('agent_config', 'embedding_api_key',
  'embedding_api_key VARCHAR(1024) NULL COMMENT ''向量接口密钥密文，规则同 llm_api_key；只在单独填写了向量地址时使用，可以为空（如本机 Ollama）'' AFTER embedding_base_url');

DROP PROCEDURE IF EXISTS zw_add_column;
