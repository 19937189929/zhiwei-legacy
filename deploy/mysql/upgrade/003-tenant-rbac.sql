-- 知微 003：多租户、组织架构、角色、菜单 / 按钮权限、数据权限、知识库共享
-- 设计说明见 docs/tenant-rbac-design.md。可重复执行：套餐 / 角色的菜单只在它们还没有任何菜单时初始化，
-- 重复执行不会把管理员在界面上收回的权限重新加回去。
--
-- 存量数据全部归入租户 1（平台运营方，编码 zhiwei）。
-- 租户 2（示例科技，编码 acme）的成员由账号服务启动时的 AccountSeeder 创建（需要 BCrypt 加密密码）。

USE zhiwei_agent;

DROP PROCEDURE IF EXISTS zw_add_column;
DROP PROCEDURE IF EXISTS zw_add_index;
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
-- 索引不存在才添加
CREATE PROCEDURE zw_add_index(IN tbl VARCHAR(64), IN idx VARCHAR(64), IN ddl TEXT)
BEGIN
  IF (SELECT COUNT(*) FROM information_schema.STATISTICS
      WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = tbl AND INDEX_NAME = idx) = 0 THEN
    SET @s = CONCAT('ALTER TABLE ', tbl, ' ADD ', ddl);
    PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;
  END IF;
END$$
DELIMITER ;

-- ============================================================ 1. 平台级表

CREATE TABLE IF NOT EXISTS sys_tenant_package (
  id                    BIGINT       NOT NULL COMMENT '主键',
  name                  VARCHAR(64)  NOT NULL COMMENT '套餐名称',
  max_users             INT          NOT NULL DEFAULT 50 COMMENT '成员上限，0 表示不限',
  default_monthly_tokens BIGINT      NOT NULL DEFAULT 200000 COMMENT '新成员默认月度 Token 额度',
  default_storage_bytes BIGINT       NOT NULL DEFAULT 209715200 COMMENT '新成员默认存储空间（字节）',
  status                TINYINT      NOT NULL DEFAULT 1 COMMENT '1 启用 0 停用',
  remark                VARCHAR(255) NULL COMMENT '说明',
  created_at            DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at            DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='租户套餐：决定租户可用的菜单上限与资源默认值';

CREATE TABLE IF NOT EXISTS sys_package_menu (
  package_id BIGINT NOT NULL COMMENT '套餐 ID',
  menu_id    BIGINT NOT NULL COMMENT '菜单 ID',
  PRIMARY KEY (package_id, menu_id),
  KEY idx_package_menu_menu (menu_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='套餐包含的菜单';

CREATE TABLE IF NOT EXISTS sys_tenant (
  id            BIGINT       NOT NULL COMMENT '主键；1 为平台运营方',
  code          VARCHAR(32)  NOT NULL COMMENT '租户编码，登录时输入，全局唯一',
  name          VARCHAR(100) NOT NULL COMMENT '企业名称',
  package_id    BIGINT       NOT NULL COMMENT '订阅的套餐',
  status        TINYINT      NOT NULL DEFAULT 1 COMMENT '1 正常 0 停用',
  expire_at     DATETIME     NULL COMMENT '到期时间，NULL 表示长期有效',
  contact_name  VARCHAR(64)  NULL COMMENT '联系人',
  contact_phone VARCHAR(32)  NULL COMMENT '联系电话',
  allow_register TINYINT     NOT NULL DEFAULT 0 COMMENT '是否允许自助注册加入该租户',
  created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  deleted       TINYINT      NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_tenant_code (code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='租户（企业）';

CREATE TABLE IF NOT EXISTS sys_menu (
  id         BIGINT       NOT NULL COMMENT '主键，固定编号便于脚本维护',
  parent_id  BIGINT       NOT NULL DEFAULT 0 COMMENT '父菜单，0 为顶级',
  name       VARCHAR(64)  NOT NULL COMMENT '名称',
  type       CHAR(1)      NOT NULL COMMENT 'D 目录 / M 菜单 / B 按钮',
  path       VARCHAR(128) NULL COMMENT '前端路由，按钮为空',
  icon       VARCHAR(64)  NULL COMMENT '图标名（lucide）',
  perm       VARCHAR(100) NULL COMMENT '权限码，目录可为空',
  scope      VARCHAR(16)  NOT NULL DEFAULT 'WORKSPACE' COMMENT 'WORKSPACE 工作台 / CONSOLE 控制台 / PLATFORM 平台',
  sort       INT          NOT NULL DEFAULT 0 COMMENT '同级排序',
  visible    TINYINT      NOT NULL DEFAULT 1 COMMENT '是否在导航中显示',
  status     TINYINT      NOT NULL DEFAULT 1 COMMENT '1 启用 0 停用（停用后任何角色都不再拥有）',
  created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  KEY idx_menu_parent (parent_id, sort)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='菜单与按钮权限（平台统一定义）';

-- ============================================================ 2. 租户级表

CREATE TABLE IF NOT EXISTS sys_dept (
  id         BIGINT       NOT NULL COMMENT '主键',
  tenant_id  BIGINT       NOT NULL COMMENT '租户',
  parent_id  BIGINT       NOT NULL DEFAULT 0 COMMENT '上级部门，0 为根',
  ancestors  VARCHAR(500) NOT NULL DEFAULT '0' COMMENT '祖先路径，如 0,1001,1002；用于子树查询与整体迁移',
  name       VARCHAR(64)  NOT NULL COMMENT '部门名称',
  sort       INT          NOT NULL DEFAULT 0,
  leader_id  BIGINT       NULL COMMENT '负责人用户 ID',
  status     TINYINT      NOT NULL DEFAULT 1,
  created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  deleted    TINYINT      NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  KEY idx_dept_tenant_parent (tenant_id, parent_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='部门（组织树）';

CREATE TABLE IF NOT EXISTS sys_role (
  id         BIGINT       NOT NULL COMMENT '主键',
  tenant_id  BIGINT       NOT NULL COMMENT '租户',
  code       VARCHAR(32)  NOT NULL COMMENT '角色编码，租户内唯一',
  name       VARCHAR(64)  NOT NULL COMMENT '角色名称',
  data_scope VARCHAR(20)  NOT NULL DEFAULT 'SELF' COMMENT 'ALL / DEPT_AND_CHILD / DEPT / CUSTOM / SELF',
  built_in   TINYINT      NOT NULL DEFAULT 0 COMMENT '内置角色不可删除、编码不可改',
  status     TINYINT      NOT NULL DEFAULT 1,
  sort       INT          NOT NULL DEFAULT 0,
  remark     VARCHAR(255) NULL,
  created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  deleted    TINYINT      NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_role_tenant_code (tenant_id, code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='角色';

CREATE TABLE IF NOT EXISTS sys_user_role (
  user_id BIGINT NOT NULL,
  role_id BIGINT NOT NULL,
  PRIMARY KEY (user_id, role_id),
  KEY idx_user_role_role (role_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户-角色';

CREATE TABLE IF NOT EXISTS sys_role_menu (
  role_id BIGINT NOT NULL,
  menu_id BIGINT NOT NULL,
  PRIMARY KEY (role_id, menu_id),
  KEY idx_role_menu_menu (menu_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='角色-菜单';

CREATE TABLE IF NOT EXISTS sys_role_dept (
  role_id BIGINT NOT NULL,
  dept_id BIGINT NOT NULL,
  PRIMARY KEY (role_id, dept_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='角色自定义数据范围（data_scope = CUSTOM）';

-- ============================================================ 3. 业务表加 tenant_id（存量数据归租户 1）

CALL zw_add_column('sys_user',          'tenant_id', 'tenant_id BIGINT NOT NULL DEFAULT 1 COMMENT ''租户'' AFTER id');
CALL zw_add_column('sys_user',          'dept_id',   'dept_id BIGINT NULL COMMENT ''所属部门'' AFTER tenant_id');
CALL zw_add_column('user_quota',        'tenant_id', 'tenant_id BIGINT NOT NULL DEFAULT 1 COMMENT ''租户'' AFTER id');
CALL zw_add_column('sys_notification',  'tenant_id', 'tenant_id BIGINT NOT NULL DEFAULT 1 COMMENT ''租户'' AFTER id');
CALL zw_add_column('sys_audit_login',   'tenant_id', 'tenant_id BIGINT NOT NULL DEFAULT 1 COMMENT ''租户'' AFTER id');
CALL zw_add_column('knowledge_base',    'tenant_id', 'tenant_id BIGINT NOT NULL DEFAULT 1 COMMENT ''租户'' AFTER id');
CALL zw_add_column('knowledge_base',    'dept_id',   'dept_id BIGINT NULL COMMENT ''所属部门，创建时取创建者部门'' AFTER owner_id');
CALL zw_add_column('knowledge_base',    'visibility','visibility VARCHAR(16) NOT NULL DEFAULT ''PRIVATE'' COMMENT ''PRIVATE 仅自己 / DEPT 本部门及下级 / TENANT 全公司'' AFTER dept_id');
CALL zw_add_column('kb_document',       'tenant_id', 'tenant_id BIGINT NOT NULL DEFAULT 1 COMMENT ''租户'' AFTER id');
CALL zw_add_column('chat_conversation', 'tenant_id', 'tenant_id BIGINT NOT NULL DEFAULT 1 COMMENT ''租户'' AFTER id');
CALL zw_add_column('chat_message',      'tenant_id', 'tenant_id BIGINT NOT NULL DEFAULT 1 COMMENT ''租户'' AFTER id');
CALL zw_add_column('chat_feedback',     'tenant_id', 'tenant_id BIGINT NOT NULL DEFAULT 1 COMMENT ''租户'' AFTER id');
CALL zw_add_column('chat_usage_daily',  'tenant_id', 'tenant_id BIGINT NOT NULL DEFAULT 1 COMMENT ''租户'' AFTER id');
CALL zw_add_column('sys_operation_log', 'tenant_id', 'tenant_id BIGINT NOT NULL DEFAULT 1 COMMENT ''租户'' AFTER id');
CALL zw_add_column('export_task',       'tenant_id', 'tenant_id BIGINT NOT NULL DEFAULT 1 COMMENT ''租户'' AFTER id');
CALL zw_add_column('sys_export_quota',  'tenant_id', 'tenant_id BIGINT NOT NULL DEFAULT 1 COMMENT ''租户'' AFTER id');

-- 存量数据补齐后去掉默认值：之后任何漏带租户的写入都会直接报错，而不是悄悄落进租户 1
ALTER TABLE sys_user          ALTER COLUMN tenant_id DROP DEFAULT;
ALTER TABLE user_quota        ALTER COLUMN tenant_id DROP DEFAULT;
ALTER TABLE sys_notification  ALTER COLUMN tenant_id DROP DEFAULT;
ALTER TABLE sys_audit_login   ALTER COLUMN tenant_id DROP DEFAULT;
ALTER TABLE knowledge_base    ALTER COLUMN tenant_id DROP DEFAULT;
ALTER TABLE kb_document       ALTER COLUMN tenant_id DROP DEFAULT;
ALTER TABLE chat_conversation ALTER COLUMN tenant_id DROP DEFAULT;
ALTER TABLE chat_message      ALTER COLUMN tenant_id DROP DEFAULT;
ALTER TABLE chat_feedback     ALTER COLUMN tenant_id DROP DEFAULT;
ALTER TABLE chat_usage_daily  ALTER COLUMN tenant_id DROP DEFAULT;
ALTER TABLE sys_operation_log ALTER COLUMN tenant_id DROP DEFAULT;
ALTER TABLE export_task       ALTER COLUMN tenant_id DROP DEFAULT;
ALTER TABLE sys_export_quota  ALTER COLUMN tenant_id DROP DEFAULT;

-- 用户名改为租户内唯一
SET @has_old = (SELECT COUNT(*) FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sys_user' AND INDEX_NAME = 'uk_sys_user_username');
SET @s = IF(@has_old > 0, 'ALTER TABLE sys_user DROP INDEX uk_sys_user_username', 'SELECT 1');
PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;
CALL zw_add_index('sys_user', 'uk_user_tenant_username', 'UNIQUE KEY uk_user_tenant_username (tenant_id, username)');
CALL zw_add_index('sys_user', 'idx_user_tenant_dept', 'KEY idx_user_tenant_dept (tenant_id, dept_id)');
CALL zw_add_index('knowledge_base', 'idx_kb_tenant_visibility', 'KEY idx_kb_tenant_visibility (tenant_id, visibility, dept_id)');
CALL zw_add_index('kb_document', 'idx_doc_tenant', 'KEY idx_doc_tenant (tenant_id, kb_id)');
CALL zw_add_index('chat_conversation', 'idx_conv_tenant', 'KEY idx_conv_tenant (tenant_id, user_id)');
-- 每日用量与导出次数的唯一键加上租户（用户 ID 全局唯一，加租户是为了让按租户统计走索引）
CALL zw_add_index('chat_usage_daily', 'idx_usage_tenant_date', 'KEY idx_usage_tenant_date (tenant_id, stat_date)');

-- ============================================================ 4. 种子：菜单

INSERT INTO sys_menu (id, parent_id, name, type, path, icon, perm, scope, sort) VALUES
 (100,   0,   '工作台',     'D', NULL,                 'LayoutGrid',      NULL,                          'WORKSPACE', 1),
 (101,   100, '首页',       'M', '/app',               'LayoutDashboard', 'workspace:home:view',         'WORKSPACE', 1),
 (102,   100, '对话',       'M', '/app/chat',          'MessagesSquare',  'chat:conversation:view',      'WORKSPACE', 2),
 (10201, 102, '发送提问',   'B', NULL, NULL, 'chat:message:send',           'WORKSPACE', 1),
 (10202, 102, '删除会话',   'B', NULL, NULL, 'chat:conversation:delete',    'WORKSPACE', 2),
 (103,   100, '知识库',     'M', '/app/knowledge',     'Library',         'knowledge:base:view',         'WORKSPACE', 3),
 (10301, 103, '新建知识库', 'B', NULL, NULL, 'knowledge:base:create',       'WORKSPACE', 1),
 (10302, 103, '编辑知识库', 'B', NULL, NULL, 'knowledge:base:edit',         'WORKSPACE', 2),
 (10303, 103, '删除知识库', 'B', NULL, NULL, 'knowledge:base:delete',       'WORKSPACE', 3),
 (10304, 103, '共享知识库', 'B', NULL, NULL, 'knowledge:base:share',        'WORKSPACE', 4),
 (10305, 103, '上传文档',   'B', NULL, NULL, 'knowledge:document:upload',   'WORKSPACE', 5),
 (10306, 103, '删除文档',   'B', NULL, NULL, 'knowledge:document:delete',   'WORKSPACE', 6),
 (10307, 103, '下载原文',   'B', NULL, NULL, 'knowledge:document:download', 'WORKSPACE', 7),
 (104,   100, '用量',       'M', '/app/usage',         'Gauge',           'usage:view',                  'WORKSPACE', 4),
 (105,   100, '通知',       'M', '/app/notifications', 'Bell',            'notice:view',                 'WORKSPACE', 5),
 (106,   100, '个人中心',   'M', '/app/profile',       'UserRound',       'profile:view',                'WORKSPACE', 6),

 (200,   0,   '运营控制台', 'D', NULL,                 'Activity',        NULL,                          'CONSOLE', 2),
 (201,   200, '总览',       'M', '/admin',             'Activity',        'console:dashboard:view',      'CONSOLE', 1),
 (202,   200, '组织架构',   'M', '/admin/depts',       'Network',         'system:dept:view',            'CONSOLE', 2),
 (20201, 202, '新增部门',   'B', NULL, NULL, 'system:dept:create',          'CONSOLE', 1),
 (20202, 202, '编辑部门',   'B', NULL, NULL, 'system:dept:edit',            'CONSOLE', 2),
 (20203, 202, '删除部门',   'B', NULL, NULL, 'system:dept:delete',          'CONSOLE', 3),
 (203,   200, '用户管理',   'M', '/admin/users',       'Users',           'system:user:view',            'CONSOLE', 3),
 (20301, 203, '新增用户',   'B', NULL, NULL, 'system:user:create',          'CONSOLE', 1),
 (20302, 203, '编辑用户',   'B', NULL, NULL, 'system:user:edit',            'CONSOLE', 2),
 (20303, 203, '调整额度',   'B', NULL, NULL, 'system:user:quota',           'CONSOLE', 3),
 (20304, 203, '重置密码',   'B', NULL, NULL, 'system:user:reset-password',  'CONSOLE', 4),
 (20305, 203, '分配角色',   'B', NULL, NULL, 'system:user:assign-role',     'CONSOLE', 5),
 (204,   200, '角色管理',   'M', '/admin/roles',       'ShieldCheck',     'system:role:view',            'CONSOLE', 4),
 (20401, 204, '新增角色',   'B', NULL, NULL, 'system:role:create',          'CONSOLE', 1),
 (20402, 204, '编辑角色',   'B', NULL, NULL, 'system:role:edit',            'CONSOLE', 2),
 (20403, 204, '删除角色',   'B', NULL, NULL, 'system:role:delete',          'CONSOLE', 3),
 (20404, 204, '分配权限',   'B', NULL, NULL, 'system:role:assign-menu',     'CONSOLE', 4),
 (205,   200, '菜单管理',   'M', '/admin/menus',       'ListTree',        'system:menu:view',            'CONSOLE', 5),
 (20501, 205, '编辑菜单',   'B', NULL, NULL, 'platform:menu:edit',          'PLATFORM', 1),
 (206,   200, '文档运维',   'M', '/admin/documents',   'FileStack',       'console:document:view',       'CONSOLE', 6),
 (20601, 206, '重建索引',   'B', NULL, NULL, 'console:document:reindex',    'CONSOLE', 1),
 (208,   200, '用户反馈',   'M', '/admin/feedback',    'MessageSquareWarning', 'console:feedback:view',  'CONSOLE', 8),
 (20801, 208, '处理反馈',   'B', NULL, NULL, 'console:feedback:handle',     'CONSOLE', 1),
 (209,   200, '数据导出',   'M', '/admin/exports',     'Download',        'console:export:view',         'CONSOLE', 9),
 (20901, 209, '创建导出',   'B', NULL, NULL, 'console:export:create',       'CONSOLE', 1),
 (210,   200, '审计日志',   'M', '/admin/logs',        'ScrollText',      'console:log:view',            'CONSOLE', 10),

 (300,   0,   '平台管理',   'D', NULL,                 'Building2',       NULL,                          'PLATFORM', 3),
 (301,   300, '租户管理',   'M', '/admin/tenants',     'Building2',       'platform:tenant:view',        'PLATFORM', 1),
 (30101, 301, '新增租户',   'B', NULL, NULL, 'platform:tenant:create',      'PLATFORM', 1),
 (30102, 301, '编辑租户',   'B', NULL, NULL, 'platform:tenant:edit',        'PLATFORM', 2),
 (30103, 301, '启停租户',   'B', NULL, NULL, 'platform:tenant:status',      'PLATFORM', 3),
 (302,   300, '套餐管理',   'M', '/admin/packages',    'Package',         'platform:package:view',       'PLATFORM', 2),
 (30201, 302, '编辑套餐',   'B', NULL, NULL, 'platform:package:edit',       'PLATFORM', 1),
 (303,   300, 'Agent 配置', 'M', '/admin/agent',       'Bot',             'platform:agent:view',         'PLATFORM', 3),
 (30301, 303, '发布配置',   'B', NULL, NULL, 'platform:agent:edit',         'PLATFORM', 1)
ON DUPLICATE KEY UPDATE parent_id = VALUES(parent_id), name = VALUES(name), type = VALUES(type), path = VALUES(path),
  icon = VALUES(icon), perm = VALUES(perm), scope = VALUES(scope), sort = VALUES(sort);

-- ============================================================ 5. 种子：套餐

INSERT INTO sys_tenant_package (id, name, max_users, default_monthly_tokens, default_storage_bytes, remark) VALUES
 (1, '平台版', 0,   200000, 104857600,  '平台运营方专用，包含全部菜单'),
 (2, '企业版', 500, 500000, 1073741824, '工作台 + 完整运营控制台'),
 (3, '基础版', 50,  200000, 209715200,  '工作台 + 基础管理（无导出、审计）')
ON DUPLICATE KEY UPDATE name = VALUES(name);

-- 平台版：全部菜单
INSERT IGNORE INTO sys_package_menu (package_id, menu_id)
  SELECT 1, id FROM sys_menu WHERE NOT EXISTS (SELECT 1 FROM sys_package_menu x WHERE x.package_id = 1);
-- 企业版：工作台 + 控制台（平台菜单与平台专属按钮除外）
INSERT IGNORE INTO sys_package_menu (package_id, menu_id)
  SELECT 2, id FROM sys_menu WHERE scope IN ('WORKSPACE', 'CONSOLE')
    AND NOT EXISTS (SELECT 1 FROM sys_package_menu x WHERE x.package_id = 2);
-- 基础版：工作台 + 总览、组织、用户、角色、菜单查看、文档运维、反馈
INSERT IGNORE INTO sys_package_menu (package_id, menu_id)
  SELECT 3, id FROM sys_menu
  WHERE (scope = 'WORKSPACE'
     OR id IN (200, 201, 202, 20201, 20202, 20203, 203, 20301, 20302, 20303, 20304, 20305,
               204, 20401, 20402, 20403, 20404, 205, 206, 20601, 208, 20801))
    AND NOT EXISTS (SELECT 1 FROM sys_package_menu x WHERE x.package_id = 3);

-- ============================================================ 6. 种子：平台租户、部门、角色
--
-- 这里只初始化"平台运营方"自己（租户 1）——真实部署后系统里本来就只有它。
-- 入驻企业由平台超管在"租户管理"里开通（自动生成根部门、4 个内置角色和企业管理员）；
-- 演示用的企业、员工、文档、对话全部由 scripts/seed_demo.py 通过公开接口创建，不写进初始化脚本。

INSERT INTO sys_tenant (id, code, name, package_id, status, expire_at, contact_name, allow_register) VALUES
 (1, 'zhiwei', '知微平台运营', 1, 1, NULL, '平台管理员', 0)
ON DUPLICATE KEY UPDATE name = VALUES(name);

INSERT INTO sys_dept (id, tenant_id, parent_id, ancestors, name, sort) VALUES
 (1001, 1, 0,    '0',              '知微平台',   1),
 (1002, 1, 1001, '0,1001',         '运营部',     1),
 (1003, 1, 1001, '0,1001',         '产品研发部', 2)
ON DUPLICATE KEY UPDATE name = VALUES(name);

-- 平台租户的内置角色。角色 ID 规则：租户 ID * 100 + 序号（入驻企业的角色由开通流程生成，用雪花 ID）
INSERT INTO sys_role (id, tenant_id, code, name, data_scope, built_in, sort, remark) VALUES
 (101, 1, 'TENANT_ADMIN',    '超级管理员', 'ALL',            1, 1, '平台租户的管理员即超级管理员'),
 (102, 1, 'DEPT_MANAGER',    '部门负责人', 'DEPT_AND_CHILD', 1, 2, NULL),
 (103, 1, 'KNOWLEDGE_ADMIN', '知识管理员', 'ALL',            1, 3, NULL),
 (104, 1, 'MEMBER',          '普通成员',   'SELF',           1, 4, NULL)
ON DUPLICATE KEY UPDATE name = VALUES(name);

-- 角色菜单 = 角色模板 ∩ 所属租户的套餐
-- TENANT_ADMIN：套餐内全部
INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
  SELECT r.id, pm.menu_id FROM sys_role r
  JOIN sys_tenant t ON t.id = r.tenant_id
  JOIN sys_package_menu pm ON pm.package_id = t.package_id
  WHERE r.code = 'TENANT_ADMIN'
    AND NOT EXISTS (SELECT 1 FROM sys_role_menu x WHERE x.role_id = r.id);
-- MEMBER：工作台（不含共享知识库）
INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
  SELECT r.id, m.id FROM sys_role r
  JOIN sys_tenant t ON t.id = r.tenant_id
  JOIN sys_menu m ON m.scope = 'WORKSPACE' AND m.id <> 10304
  JOIN sys_package_menu pm ON pm.package_id = t.package_id AND pm.menu_id = m.id
  WHERE r.code = 'MEMBER'
    AND NOT EXISTS (SELECT 1 FROM sys_role_menu x WHERE x.role_id = r.id);
-- DEPT_MANAGER：工作台全部 + 总览、组织查看、用户查看 / 编辑 / 调额度、文档运维查看、反馈查看
INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
  SELECT r.id, m.id FROM sys_role r
  JOIN sys_tenant t ON t.id = r.tenant_id
  JOIN sys_menu m ON m.scope = 'WORKSPACE' OR m.id IN (200, 201, 202, 203, 20302, 20303, 206, 208)
  JOIN sys_package_menu pm ON pm.package_id = t.package_id AND pm.menu_id = m.id
  WHERE r.code = 'DEPT_MANAGER'
    AND NOT EXISTS (SELECT 1 FROM sys_role_menu x WHERE x.role_id = r.id);
-- KNOWLEDGE_ADMIN：工作台全部 + 文档运维（含重建）+ 反馈（含处理）
INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
  SELECT r.id, m.id FROM sys_role r
  JOIN sys_tenant t ON t.id = r.tenant_id
  JOIN sys_menu m ON m.scope = 'WORKSPACE' OR m.id IN (200, 206, 20601, 208, 20801)
  JOIN sys_package_menu pm ON pm.package_id = t.package_id AND pm.menu_id = m.id
  WHERE r.code = 'KNOWLEDGE_ADMIN'
    AND NOT EXISTS (SELECT 1 FROM sys_role_menu x WHERE x.role_id = r.id);

-- ============================================================ 7. 存量用户归位

UPDATE sys_user SET dept_id = 1001 WHERE tenant_id = 1 AND username = 'admin' AND dept_id IS NULL;
UPDATE sys_user SET dept_id = 1002 WHERE tenant_id = 1 AND dept_id IS NULL;
INSERT IGNORE INTO sys_user_role (user_id, role_id) SELECT id, 101 FROM sys_user WHERE tenant_id = 1 AND role = 'ADMIN';
INSERT IGNORE INTO sys_user_role (user_id, role_id) SELECT id, 104 FROM sys_user WHERE tenant_id = 1 AND role = 'USER';
-- 存量知识库的所属部门 = 创建者部门
UPDATE knowledge_base kb JOIN sys_user u ON u.id = kb.owner_id SET kb.dept_id = u.dept_id WHERE kb.dept_id IS NULL;

DROP PROCEDURE IF EXISTS zw_add_column;
DROP PROCEDURE IF EXISTS zw_add_index;
