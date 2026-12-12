-- 知微 005：一致性加固
--   1. 额度结算记录：对话服务经事务消息表投递结算事件，账号服务以助手消息 ID 为主键去重，每条回答恰好记账一次
--   2. 文档版本号唯一：(version_group_id, version_no) 唯一，并发上传两个新版本时后到的失败并回滚，不会出现两个 v2
-- 可重复执行。

USE zhiwei_agent;

DROP PROCEDURE IF EXISTS zw_add_index;
DELIMITER $$
CREATE PROCEDURE zw_add_index(IN tbl VARCHAR(64), IN idx VARCHAR(64), IN ddl TEXT)
BEGIN
  IF (SELECT COUNT(*) FROM information_schema.STATISTICS
      WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = tbl AND INDEX_NAME = idx) = 0 THEN
    SET @s = CONCAT('ALTER TABLE ', tbl, ' ADD ', ddl);
    PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;
  END IF;
END$$
DELIMITER ;

-- ============================================================ 1. 额度结算记录

CREATE TABLE IF NOT EXISTS sys_quota_settlement (
  message_id     BIGINT      NOT NULL COMMENT '助手消息 ID：结算的幂等键，重复投递插入冲突即跳过',
  tenant_id      BIGINT      NOT NULL,
  user_id        BIGINT      NOT NULL,
  reservation_id VARCHAR(64) NULL COMMENT '对话开始时的额度预占 ID，结算后从 Redis 删除',
  tokens         BIGINT      NOT NULL COMMENT '实际消耗的 Token（输入 + 输出）',
  period         CHAR(7)     NOT NULL COMMENT '记入的账期 yyyy-MM，按对话发生时间而不是消费时间',
  settled_at     DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (message_id),
  KEY idx_settlement_user (user_id, period)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '额度结算记录（恰好一次记账）';

-- ============================================================ 2. 文档版本号唯一

-- 版本号取同一版本组所有记录（含已删除）的最大值 + 1，所以软删除的旧版本不会与新版本重号
CALL zw_add_index('kb_document', 'uk_doc_version', 'UNIQUE KEY uk_doc_version (version_group_id, version_no)');

DROP PROCEDURE IF EXISTS zw_add_index;
