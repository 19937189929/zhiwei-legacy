-- 知微 010：加密 PDF 的打开密码
--   设置了打开密码的 PDF 原来只能报"已加密"失败。现在用户在"重新解析"时填写密码，
--   密码只存密文（与模型服务 API 密钥同一套 AES-256-GCM，密钥由 INTERNAL_TOKEN 派生），
--   AI 服务下载原文时一并拿到密文、在内存里解密后打开文件；重新切片时同样可用。
-- 可重复执行。

SET NAMES utf8mb4;
USE zhiwei_agent;

DROP PROCEDURE IF EXISTS zw_add_column;
DELIMITER $$
CREATE PROCEDURE zw_add_column(IN tbl VARCHAR(64), IN col VARCHAR(64), IN ddl TEXT)
BEGIN
  IF (SELECT COUNT(*) FROM information_schema.COLUMNS
      WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = tbl AND COLUMN_NAME = col) = 0 THEN
    SET @s = CONCAT('ALTER TABLE ', tbl, ' ADD COLUMN ', ddl);
    PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;
  END IF;
END$$
DELIMITER ;

CALL zw_add_column('kb_document', 'file_password',
  'file_password VARCHAR(600) NULL COMMENT ''加密 PDF 的打开密码密文（v1:Base64(IV+密文+GCM 标签)）；NULL 表示没有设置。只给 AI 服务解析用，从不返回给前端'' AFTER error_message');

DROP PROCEDURE IF EXISTS zw_add_column;
