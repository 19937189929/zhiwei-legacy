-- 已有数据库的升级脚本：把 agent_config.version 的普通索引改为唯一索引。
-- 新环境由 init/01-schema.sql 直接建好唯一索引；本脚本可重复执行（索引已经是唯一索引时什么也不做），
-- 所以容器初始化时也会和其他升级脚本一起按编号执行一遍。
--
-- 执行前先检查是否已存在重复版本号，有结果时需要先手动处理（例如把较晚的一行 version 改为当前最大值 + 1）：
--   SELECT version, COUNT(*) FROM agent_config GROUP BY version HAVING COUNT(*) > 1;

USE zhiwei_agent;

SET @has_old = (SELECT COUNT(*) FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_config' AND INDEX_NAME = 'idx_agent_version');
SET @has_new = (SELECT COUNT(*) FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_config' AND INDEX_NAME = 'uk_agent_version');
SET @sql = CASE
    WHEN @has_old > 0 AND @has_new = 0 THEN
        'ALTER TABLE agent_config DROP INDEX idx_agent_version, ADD UNIQUE KEY uk_agent_version (version)'
    WHEN @has_old > 0 THEN 'ALTER TABLE agent_config DROP INDEX idx_agent_version'
    WHEN @has_new = 0 THEN 'ALTER TABLE agent_config ADD UNIQUE KEY uk_agent_version (version)'
    ELSE 'SELECT 1'
END;
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;
