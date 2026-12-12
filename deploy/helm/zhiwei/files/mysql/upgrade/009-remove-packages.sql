-- 知微 009：取消套餐与计费，企业自己接入大模型
--   产品不再按套餐收费：没有套餐、没有账单、没有成员数上限；企业在自己的控制台里配置模型服务
--   （接口地址、API 密钥、模型名），想用哪家就用哪家，费用由企业和模型服务商直接结算。
--
--   1. 菜单：删除「套餐管理」「账单」；「Agent 配置」从平台管理移到企业控制台（console:agent:*），每家企业自己配。
--      可用菜单的规则改为：平台运营方可用全部菜单，其他企业可用 scope <> 'PLATFORM' 的全部菜单。
--      原来受套餐限制、没能分配给内置角色的菜单，按内置角色模板补上（只补原来套餐外的，
--      企业管理员自己从内置角色上去掉的菜单不会被加回去）。
--   2. 额度：个人 Token 上限、存储上限默认不限（NULL）；原来等于套餐默认值的改为不限，单独调整过的保留。
--      企业总池改为企业管理员自己设置的内部上限 sys_tenant.monthly_token_pool（NULL 表示不限）。
--   3. 删除 sys_tenant_package、sys_package_menu、sys_tenant_bill 三张表和 sys_tenant.package_id / token_pool_override。
--   4. agent_config 增加 tenant_id：每家企业一套版本化配置；现有配置归平台运营方。
-- 可重复执行。执行前请先备份（scripts/backup.sh）。

SET NAMES utf8mb4;
USE zhiwei_agent;

DROP PROCEDURE IF EXISTS zw_add_column;
DROP PROCEDURE IF EXISTS zw_drop_column;
DROP PROCEDURE IF EXISTS zw_drop_index;
DROP PROCEDURE IF EXISTS zw_009_from_packages;
DELIMITER $$
CREATE PROCEDURE zw_add_column(IN tbl VARCHAR(64), IN col VARCHAR(64), IN ddl TEXT)
BEGIN
  IF (SELECT COUNT(*) FROM information_schema.COLUMNS
      WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = tbl AND COLUMN_NAME = col) = 0 THEN
    SET @s = CONCAT('ALTER TABLE ', tbl, ' ADD COLUMN ', ddl);
    PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;
  END IF;
END$$
CREATE PROCEDURE zw_drop_column(IN tbl VARCHAR(64), IN col VARCHAR(64))
BEGIN
  IF (SELECT COUNT(*) FROM information_schema.COLUMNS
      WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = tbl AND COLUMN_NAME = col) > 0 THEN
    SET @s = CONCAT('ALTER TABLE ', tbl, ' DROP COLUMN ', col);
    PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;
  END IF;
END$$
CREATE PROCEDURE zw_drop_index(IN tbl VARCHAR(64), IN idx VARCHAR(64))
BEGIN
  IF (SELECT COUNT(*) FROM information_schema.STATISTICS
      WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = tbl AND INDEX_NAME = idx) > 0 THEN
    SET @s = CONCAT('ALTER TABLE ', tbl, ' DROP INDEX ', idx);
    PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;
  END IF;
END$$
-- 依赖套餐表的数据迁移：套餐表已经删除（脚本第二次执行）时跳过
CREATE PROCEDURE zw_009_from_packages()
BEGIN
  IF (SELECT COUNT(*) FROM information_schema.TABLES
      WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sys_package_menu') > 0 THEN
    -- 内置角色按模板补上原来套餐外的菜单（模板与 RoleTemplate.java 一致；企业管理员的"全部可用菜单"在下面单独授予）
    INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
      SELECT r.id, m.id
      FROM sys_role r
      JOIN sys_tenant t ON t.id = r.tenant_id
      JOIN sys_menu m ON m.scope <> 'PLATFORM'
      WHERE r.deleted = 0 AND r.built_in = 1
        AND NOT EXISTS (SELECT 1 FROM sys_package_menu pm WHERE pm.package_id = t.package_id AND pm.menu_id = m.id)
        AND (
          (r.code = 'DEPT_MANAGER' AND ((m.scope = 'WORKSPACE' AND m.id <> 10308)
             OR m.id IN (200, 201, 202, 203, 20302, 20303, 206, 208, 207, 20701, 212, 21201)))
          OR (r.code = 'KNOWLEDGE_ADMIN' AND (m.scope = 'WORKSPACE'
             OR m.id IN (200, 206, 20601, 208, 20801, 212, 21201, 213, 21301)))
          OR (r.code = 'MEMBER' AND m.scope = 'WORKSPACE' AND m.id NOT IN (10304, 10308))
        );
    -- 个人额度：等于套餐默认值（或全局默认值）的视为"没有单独设置"，改为不限；单独调整过的保留
    UPDATE user_quota q
      JOIN sys_tenant t ON t.id = q.tenant_id
      LEFT JOIN sys_tenant_package p ON p.id = t.package_id
      SET q.monthly_limit = NULL
      WHERE q.monthly_limit = COALESCE(p.default_monthly_tokens, 200000) OR q.monthly_limit = 200000;
    UPDATE user_quota q
      JOIN sys_tenant t ON t.id = q.tenant_id
      LEFT JOIN sys_tenant_package p ON p.id = t.package_id
      SET q.storage_limit_bytes = NULL
      WHERE q.storage_limit_bytes = COALESCE(p.default_storage_bytes, 104857600) OR q.storage_limit_bytes = 104857600;
  END IF;
END$$
DELIMITER ;

-- ------------------------------------------------------------------ 1. 菜单

-- Agent 配置移到企业控制台，排在知识缺口之后
UPDATE sys_menu SET parent_id = 200, scope = 'CONSOLE', perm = 'console:agent:view', sort = 14
  WHERE id = 303;
UPDATE sys_menu SET scope = 'CONSOLE', perm = 'console:agent:edit' WHERE id = 30301;

-- user_quota 两列改为可空，必须在按套餐迁移额度之前
ALTER TABLE user_quota
  MODIFY COLUMN monthly_limit BIGINT NULL DEFAULT NULL
    COMMENT '每月 Token 上限，单位 tokens；NULL 表示不限，0 表示暂停提问；由企业管理员在用户管理里调整',
  MODIFY COLUMN storage_limit_bytes BIGINT NULL DEFAULT NULL
    COMMENT '文档存储空间上限，单位字节；NULL 表示不限；按"已上传且未删除的文档总大小"计算';

CALL zw_009_from_packages();

DELETE FROM sys_role_menu WHERE menu_id IN (302, 30201, 211, 21101);
DELETE FROM sys_menu WHERE id IN (302, 30201, 211, 21101);

-- 企业管理员拥有本企业全部可用菜单（平台运营方：全部；其他企业：平台管理以外的全部）
INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
  SELECT r.id, m.id
  FROM sys_role r
  JOIN sys_menu m ON r.tenant_id = 1 OR m.scope <> 'PLATFORM'
  WHERE r.deleted = 0 AND r.code = 'TENANT_ADMIN';

-- ------------------------------------------------------------------ 2. 企业总池

CALL zw_add_column('sys_tenant', 'monthly_token_pool',
  'monthly_token_pool BIGINT NULL COMMENT ''企业每月 Token 总池（企业内部管控），NULL 表示不限；由企业管理员在额度管理里设置'' AFTER name');

-- ------------------------------------------------------------------ 3. 删除套餐与账单

DROP TABLE IF EXISTS sys_package_menu;
DROP TABLE IF EXISTS sys_tenant_package;
DROP TABLE IF EXISTS sys_tenant_bill;
CALL zw_drop_column('sys_tenant', 'token_pool_override');
CALL zw_drop_column('sys_tenant', 'package_id');

-- ------------------------------------------------------------------ 4. Agent 配置按企业

CALL zw_add_column('agent_config', 'tenant_id',
  'tenant_id BIGINT NOT NULL DEFAULT 1 COMMENT ''所属企业，关联 sys_tenant.id；每家企业一套版本化配置'' AFTER id');
ALTER TABLE agent_config ALTER COLUMN tenant_id DROP DEFAULT;
CALL zw_drop_index('agent_config', 'uk_agent_version');
CALL zw_drop_index('agent_config', 'uk_agent_tenant_version');
-- 取企业最新版本（WHERE tenant_id = ? ORDER BY version DESC LIMIT 1）；唯一约束防止并发保存得到相同版本号
ALTER TABLE agent_config ADD UNIQUE KEY uk_agent_tenant_version (tenant_id, version);
ALTER TABLE agent_config
  MODIFY COLUMN version INT NOT NULL COMMENT '企业内的配置版本号，从 1 开始每次保存 +1；生效配置取本企业 version 最大的一行',
  MODIFY COLUMN llm_base_url VARCHAR(500) NULL
    COMMENT 'OpenAI 兼容接口地址（含 /v1），可以是官方地址或中转站；NULL 表示未配置（离线模式）',
  MODIFY COLUMN llm_api_key VARCHAR(1024) NULL
    COMMENT 'API 密钥密文（v1:Base64(IV+密文+GCM 标签)），由 INTERNAL_TOKEN 派生的 AES-256 密钥加密；NULL 表示未配置（离线模式）',
  MODIFY COLUMN embedding_model VARCHAR(100) NULL
    COMMENT '向量模型名；NULL 表示使用内置离线向量。更换后已有文档需要重新切片才能用新模型做语义检索';

DROP PROCEDURE IF EXISTS zw_add_column;
DROP PROCEDURE IF EXISTS zw_drop_column;
DROP PROCEDURE IF EXISTS zw_drop_index;
DROP PROCEDURE IF EXISTS zw_009_from_packages;
