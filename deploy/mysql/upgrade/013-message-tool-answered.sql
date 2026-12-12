-- 知微 013：回答是否来自数据类工具
--   "我的额度还剩多少"这类问题由额度 / 用量 / 文档状态等工具回答，没有引用是正常的，
--   原来却被当成"知识库缺资料"上报为知识缺口。AI 服务在 usage 事件里给出 toolAnswered，
--   对话服务据此不上报，并记在消息上：之后这条回答被点踩，也不当成知识缺口。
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

CALL zw_add_column('chat_message', 'tool_answered',
  'tool_answered TINYINT(1) NOT NULL DEFAULT 0 COMMENT ''回答的数据来自数据类工具（额度、用量、文档状态等），没有引用也不算知识缺口'' AFTER citations');

DROP PROCEDURE IF EXISTS zw_add_column;
