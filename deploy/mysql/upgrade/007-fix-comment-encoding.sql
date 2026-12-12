-- 知微 007：修复表与字段注释的乱码（双重编码）
--
-- 原因：01-schema.sql 由 MySQL 官方镜像在首次启动时执行，镜像里的 mysql 客户端默认按 latin1 连接，
-- 而脚本没有 SET NAMES，于是建表语句里的中文 COMMENT 被当成 latin1 字节再转成 utf8mb4 存进了数据字典
-- （"主键" 的 UTF-8 字节 E4 B8 BB 被存成 "ä¸»"）。DataGrip、Navicat 等工具读到的就是乱码。
-- 表里的业务数据不受影响：应用和其他脚本都用 utf8mb4 连接。01-schema.sql 已补上 SET NAMES，新环境不会再出现。
--
-- 修复：把双重编码的注释按 latin1 还原成原始字节，再按 utf8mb4 解读，得到原来的中文。
-- 只改注释——表注释用 ALTER TABLE ... COMMENT；字段注释用 MODIFY COLUMN，并按 information_schema
-- 里的现有定义原样重建类型、字符集、排序规则、可空、默认值、自增和 ON UPDATE，不改变任何列的结构。
-- 判定条件"按 latin1 还原后再按 utf8mb4 读回得到的字节与原值不同、且还原结果是合法 UTF-8"，
-- 正常的中文注释还原不出合法 UTF-8，会被跳过，所以脚本可重复执行。

SET NAMES utf8mb4;

-- 还原一段双重编码的文字；不是双重编码（还原结果不是合法 UTF-8，或还原前后相同）时返回 NULL。
DROP FUNCTION IF EXISTS zhiwei_fix_text;
DELIMITER //
CREATE FUNCTION zhiwei_fix_text(t TEXT) RETURNS TEXT CHARSET utf8mb4 DETERMINISTIC
BEGIN
  DECLARE raw LONGBLOB;
  DECLARE fixed TEXT CHARSET utf8mb4;
  -- 纯 ASCII 的注释不可能是双重编码
  IF t IS NULL OR t NOT REGEXP '[^ -~]' THEN RETURN NULL; END IF;
  -- 按 latin1 还原（MySQL 的 latin1 即 cp1252）：任一字符不在这个字符集里，说明本来就是正常中文，直接跳过。
  -- 比较一律按二进制，避免 utf8mb4_0900_ai_ci 忽略重音造成误判
  IF BINARY CONVERT(CONVERT(t USING latin1) USING utf8mb4) <> BINARY t THEN RETURN NULL; END IF;
  SET raw = CAST(CONVERT(t USING latin1) AS BINARY);
  -- 还原出的字节必须是合法 UTF-8 且含有多字节字符
  IF CONVERT(CONVERT(raw USING utf8mb4) USING binary) <> raw THEN RETURN NULL; END IF;
  SET fixed = CONVERT(raw USING utf8mb4);
  IF BINARY fixed = BINARY t OR fixed NOT REGEXP '[^ -~]' THEN RETURN NULL; END IF;
  RETURN fixed;
END //
DELIMITER ;

DROP PROCEDURE IF EXISTS zhiwei_fix_comment_encoding;

DELIMITER //
CREATE PROCEDURE zhiwei_fix_comment_encoding()
BEGIN
  DECLARE done INT DEFAULT 0;
  DECLARE v_table VARCHAR(64);
  DECLARE v_comment TEXT;
  DECLARE v_column VARCHAR(64);
  DECLARE v_type TEXT;
  DECLARE v_charset VARCHAR(64);
  DECLARE v_collation VARCHAR(64);
  DECLARE v_nullable VARCHAR(3);
  DECLARE v_default TEXT;
  DECLARE v_extra VARCHAR(256);
  DECLARE v_data_type VARCHAR(64);
  DECLARE v_fixed TEXT;
  DECLARE v_sql TEXT;

  -- 表注释
  DECLARE table_cursor CURSOR FOR
    SELECT table_name, table_comment
    FROM information_schema.tables
    WHERE table_schema = DATABASE() AND table_type = 'BASE TABLE' AND table_comment <> '';

  -- 字段注释
  DECLARE column_cursor CURSOR FOR
    SELECT table_name, column_name, column_type, character_set_name, collation_name,
           is_nullable, column_default, extra, data_type, column_comment
    FROM information_schema.columns
    WHERE table_schema = DATABASE() AND column_comment <> ''
    ORDER BY table_name, ordinal_position;

  DECLARE CONTINUE HANDLER FOR NOT FOUND SET done = 1;

  OPEN table_cursor;
  table_loop: LOOP
    FETCH table_cursor INTO v_table, v_comment;
    IF done THEN LEAVE table_loop; END IF;
    SET v_fixed = zhiwei_fix_text(v_comment);
    IF v_fixed IS NOT NULL THEN
      SET @ddl = CONCAT('ALTER TABLE `', v_table, '` COMMENT = ', QUOTE(v_fixed));
      PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
    END IF;
  END LOOP;
  CLOSE table_cursor;

  SET done = 0;
  OPEN column_cursor;
  column_loop: LOOP
    FETCH column_cursor INTO v_table, v_column, v_type, v_charset, v_collation,
                             v_nullable, v_default, v_extra, v_data_type, v_comment;
    IF done THEN LEAVE column_loop; END IF;
    SET v_fixed = zhiwei_fix_text(v_comment);
    IF v_fixed IS NOT NULL THEN
      SET v_sql = CONCAT('ALTER TABLE `', v_table, '` MODIFY COLUMN `', v_column, '` ', v_type);
      IF v_charset IS NOT NULL THEN
        SET v_sql = CONCAT(v_sql, ' CHARACTER SET ', v_charset, ' COLLATE ', v_collation);
      END IF;
      SET v_sql = CONCAT(v_sql, IF(v_nullable = 'NO', ' NOT NULL', ' NULL'));
      -- 默认值：表达式默认值（CURRENT_TIMESTAMP 等，extra 带 DEFAULT_GENERATED）原样写；
      -- 字符串、日期类加引号；数字直接写；NULL 默认值只在可空列上写出
      IF v_default IS NOT NULL THEN
        IF v_extra LIKE '%DEFAULT_GENERATED%' THEN
          SET v_sql = CONCAT(v_sql, ' DEFAULT ', v_default);
        ELSEIF v_data_type IN ('tinyint', 'smallint', 'mediumint', 'int', 'bigint', 'decimal', 'float', 'double') THEN
          SET v_sql = CONCAT(v_sql, ' DEFAULT ', v_default);
        ELSE
          SET v_sql = CONCAT(v_sql, ' DEFAULT ', QUOTE(v_default));
        END IF;
      ELSEIF v_nullable = 'YES' AND v_data_type NOT IN ('text', 'mediumtext', 'longtext', 'blob', 'mediumblob', 'longblob', 'json') THEN
        SET v_sql = CONCAT(v_sql, ' DEFAULT NULL');
      END IF;
      IF v_extra LIKE '%auto_increment%' THEN
        SET v_sql = CONCAT(v_sql, ' AUTO_INCREMENT');
      END IF;
      IF v_extra LIKE '%on update CURRENT_TIMESTAMP%' THEN
        SET v_sql = CONCAT(v_sql, ' ON UPDATE CURRENT_TIMESTAMP');
      END IF;
      SET @ddl = CONCAT(v_sql, ' COMMENT ', QUOTE(v_fixed));
      PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
    END IF;
  END LOOP;
  CLOSE column_cursor;
END //
DELIMITER ;

CALL zhiwei_fix_comment_encoding();

DROP PROCEDURE IF EXISTS zhiwei_fix_comment_encoding;
DROP FUNCTION IF EXISTS zhiwei_fix_text;
