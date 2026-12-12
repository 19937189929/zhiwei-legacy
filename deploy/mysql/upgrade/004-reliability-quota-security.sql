-- 知微 004：可靠消息、读模型冗余、三级额度池与账单、文档密级、文档生命周期与修订任务、知识缺口
-- 可重复执行（判断表 / 列是否存在；种子数据只在缺失时写入）。

USE zhiwei_agent;

DROP PROCEDURE IF EXISTS zw_add_column;
DROP PROCEDURE IF EXISTS zw_add_index;
DELIMITER $$
CREATE PROCEDURE zw_add_column(IN tbl VARCHAR(64), IN col VARCHAR(64), IN ddl TEXT)
BEGIN
  IF (SELECT COUNT(*) FROM information_schema.COLUMNS
      WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = tbl AND COLUMN_NAME = col) = 0 THEN
    SET @s = CONCAT('ALTER TABLE ', tbl, ' ADD COLUMN ', ddl);
    PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;
  END IF;
END$$
CREATE PROCEDURE zw_add_index(IN tbl VARCHAR(64), IN idx VARCHAR(64), IN ddl TEXT)
BEGIN
  IF (SELECT COUNT(*) FROM information_schema.STATISTICS
      WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = tbl AND INDEX_NAME = idx) = 0 THEN
    SET @s = CONCAT('ALTER TABLE ', tbl, ' ADD ', ddl);
    PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;
  END IF;
END$$
DELIMITER ;

-- ============================================================ 1. 事务消息表（Transactional Outbox）

CREATE TABLE IF NOT EXISTS sys_outbox_message (
  id             BIGINT       NOT NULL COMMENT '雪花 ID，同时作为 AMQP message-id',
  producer       VARCHAR(64)  NOT NULL COMMENT '生产者服务名，每个服务的中继只处理自己的消息',
  tenant_id      BIGINT       NULL COMMENT '发起业务的租户（排查用）',
  exchange_name  VARCHAR(128) NOT NULL,
  routing_key    VARCHAR(128) NOT NULL,
  payload_type   VARCHAR(255) NOT NULL COMMENT '消息体类名',
  payload        MEDIUMTEXT   NOT NULL COMMENT '消息体 JSON',
  status         VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING / SENDING / SENT / FAILED',
  attempts       INT          NOT NULL DEFAULT 0,
  next_retry_at  DATETIME     NOT NULL,
  claimed_at     DATETIME     NULL,
  last_error     VARCHAR(500) NULL,
  request_id     VARCHAR(64)  NULL,
  created_at     DATETIME     NOT NULL,
  sent_at        DATETIME     NULL,
  PRIMARY KEY (id),
  KEY idx_outbox_due (producer, status, next_retry_at),
  KEY idx_outbox_sent (producer, status, sent_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='事务消息表：与业务数据同事务写入，中继投递并等待 Broker 确认';

-- ============================================================ 2. 读模型冗余：知识库上的创建者 / 部门名称

CALL zw_add_column('knowledge_base', 'owner_name', 'owner_name VARCHAR(64) NULL COMMENT ''创建者展示名（冗余，directory.changed 事件同步）'' AFTER owner_id');
CALL zw_add_column('knowledge_base', 'dept_name',  'dept_name VARCHAR(64) NULL COMMENT ''所属部门名称（冗余，directory.changed 事件同步）'' AFTER dept_id');
-- 一次性回填：迁移脚本里 JOIN 一次没有问题，运行期的查询不再 JOIN 账号域的表
UPDATE knowledge_base kb JOIN sys_user u ON u.id = kb.owner_id
   SET kb.owner_name = COALESCE(NULLIF(u.nickname, ''), u.username)
 WHERE kb.owner_name IS NULL;
UPDATE knowledge_base kb JOIN sys_dept d ON d.id = kb.dept_id
   SET kb.dept_name = d.name
 WHERE kb.dept_name IS NULL;

-- ============================================================ 3. 三级额度池（企业 → 部门 → 个人）与账单

CALL zw_add_column('sys_tenant_package', 'monthly_token_pool', 'monthly_token_pool BIGINT NOT NULL DEFAULT 0 COMMENT ''企业每月 Token 总池，0 表示不限'' AFTER default_storage_bytes');
CALL zw_add_column('sys_tenant_package', 'price_per_k_tokens', 'price_per_k_tokens DECIMAL(10,4) NOT NULL DEFAULT 0 COMMENT ''每千 Token 单价（元）'' AFTER monthly_token_pool');
CALL zw_add_column('sys_tenant', 'token_pool_override', 'token_pool_override BIGINT NULL COMMENT ''企业单独加购后的总池，NULL 表示按套餐'' AFTER package_id');

UPDATE sys_tenant_package SET monthly_token_pool = 20000000, price_per_k_tokens = 0.0200 WHERE id = 2 AND monthly_token_pool = 0;
UPDATE sys_tenant_package SET monthly_token_pool = 2000000,  price_per_k_tokens = 0.0300 WHERE id = 3 AND monthly_token_pool = 0;

CREATE TABLE IF NOT EXISTS sys_dept_quota (
  dept_id       BIGINT   NOT NULL COMMENT '部门',
  tenant_id     BIGINT   NOT NULL COMMENT '租户',
  monthly_limit BIGINT   NOT NULL COMMENT '本部门（含全部下级部门）每月 Token 上限',
  updated_by    BIGINT   NULL,
  updated_at    DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (dept_id),
  KEY idx_dept_quota_tenant (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='部门额度分配（没有记录表示不单独限制，只受上级与企业总池约束）';

CREATE TABLE IF NOT EXISTS sys_dept_usage (
  dept_id     BIGINT  NOT NULL,
  period      CHAR(7) NOT NULL COMMENT 'yyyy-MM',
  tenant_id   BIGINT  NOT NULL,
  used_tokens BIGINT  NOT NULL DEFAULT 0 COMMENT '本部门及全部下级部门成员的用量（按部门路径逐级累加）',
  PRIMARY KEY (dept_id, period),
  KEY idx_dept_usage_tenant (tenant_id, period)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='部门月度用量（汇总到每一级上级部门）';

CREATE TABLE IF NOT EXISTS sys_tenant_usage (
  tenant_id   BIGINT  NOT NULL,
  period      CHAR(7) NOT NULL,
  used_tokens BIGINT  NOT NULL DEFAULT 0,
  PRIMARY KEY (tenant_id, period)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='企业月度用量';

CREATE TABLE IF NOT EXISTS sys_tenant_bill (
  id           BIGINT        NOT NULL,
  tenant_id    BIGINT        NOT NULL,
  period       CHAR(7)       NOT NULL,
  token_pool   BIGINT        NOT NULL DEFAULT 0 COMMENT '出账时的总池（0 不限）',
  total_tokens BIGINT        NOT NULL DEFAULT 0,
  unit_price   DECIMAL(10,4) NOT NULL DEFAULT 0 COMMENT '每千 Token 单价（出账时快照）',
  amount       DECIMAL(14,2) NOT NULL DEFAULT 0,
  status       VARCHAR(16)   NOT NULL DEFAULT 'UNPAID' COMMENT 'UNPAID / PAID',
  detail       TEXT          NULL COMMENT '一级部门用量明细 JSON',
  generated_at DATETIME      NOT NULL,
  paid_at      DATETIME      NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_bill_tenant_period (tenant_id, period)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='企业月度账单';

-- ============================================================ 4. 新菜单 / 按钮（额度、账单、密级、修订任务、知识缺口）

INSERT INTO sys_menu (id, parent_id, name, type, path, icon, perm, scope, sort) VALUES
 (107,   100, '我的任务',     'M', '/app/tasks',      'ClipboardList',  'task:mine:view',              'WORKSPACE', 7),
 (10308, 103, '设置密级',     'B', NULL, NULL, 'knowledge:document:classify', 'WORKSPACE', 8),
 (207,   200, '额度管理',     'M', '/admin/quota',    'Coins',          'console:quota:view',          'CONSOLE', 7),
 (20701, 207, '分配部门额度', 'B', NULL, NULL, 'console:quota:edit',          'CONSOLE', 1),
 (211,   200, '账单',         'M', '/admin/bills',    'Receipt',        'console:bill:view',           'CONSOLE', 11),
 (21101, 211, '确认收款',     'B', NULL, NULL, 'platform:bill:edit',          'PLATFORM', 1),
 (212,   200, '修订任务',     'M', '/admin/tasks',    'ClipboardCheck', 'console:task:view',           'CONSOLE', 12),
 (21201, 212, '处理任务',     'B', NULL, NULL, 'console:task:handle',         'CONSOLE', 1),
 (213,   200, '知识缺口',     'M', '/admin/gaps',     'SearchX',        'console:gap:view',            'CONSOLE', 13),
 (21301, 213, '生成补充任务', 'B', NULL, NULL, 'console:gap:handle',          'CONSOLE', 1)
ON DUPLICATE KEY UPDATE parent_id = VALUES(parent_id), name = VALUES(name), type = VALUES(type), path = VALUES(path),
  icon = VALUES(icon), perm = VALUES(perm), scope = VALUES(scope), sort = VALUES(sort);

-- 套餐：平台版全部；企业版全部工作台 / 控制台新菜单；基础版没有知识缺口。只在套餐还没有任何新菜单时写入
INSERT IGNORE INTO sys_package_menu (package_id, menu_id)
  SELECT 1, m.id FROM sys_menu m WHERE m.id IN (107, 10308, 207, 20701, 211, 21101, 212, 21201, 213, 21301)
    AND NOT EXISTS (SELECT 1 FROM sys_package_menu x WHERE x.package_id = 1 AND x.menu_id IN (107, 207, 211, 212, 213));
INSERT IGNORE INTO sys_package_menu (package_id, menu_id)
  SELECT 2, m.id FROM sys_menu m WHERE m.id IN (107, 10308, 207, 20701, 211, 212, 21201, 213, 21301)
    AND NOT EXISTS (SELECT 1 FROM sys_package_menu x WHERE x.package_id = 2 AND x.menu_id IN (107, 207, 211, 212, 213));
INSERT IGNORE INTO sys_package_menu (package_id, menu_id)
  SELECT 3, m.id FROM sys_menu m WHERE m.id IN (107, 10308, 207, 20701, 211, 212, 21201)
    AND NOT EXISTS (SELECT 1 FROM sys_package_menu x WHERE x.package_id = 3 AND x.menu_id IN (107, 207, 211, 212));

-- 内置角色补上新菜单（模板 ∩ 套餐）；只在角色还没有任何新菜单时写入，不覆盖管理员的调整
INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
  SELECT r.id, pm.menu_id FROM sys_role r
  JOIN sys_tenant t ON t.id = r.tenant_id
  JOIN sys_package_menu pm ON pm.package_id = t.package_id
  WHERE r.code = 'TENANT_ADMIN' AND pm.menu_id IN (107, 10308, 207, 20701, 211, 21101, 212, 21201, 213, 21301)
    AND NOT EXISTS (SELECT 1 FROM sys_role_menu x WHERE x.role_id = r.id AND x.menu_id IN (107, 207, 211, 212, 213));
INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
  SELECT r.id, pm.menu_id FROM sys_role r
  JOIN sys_tenant t ON t.id = r.tenant_id
  JOIN sys_package_menu pm ON pm.package_id = t.package_id
  WHERE r.code = 'DEPT_MANAGER' AND pm.menu_id IN (107, 207, 20701, 212, 21201)
    AND NOT EXISTS (SELECT 1 FROM sys_role_menu x WHERE x.role_id = r.id AND x.menu_id IN (107, 207, 212));
INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
  SELECT r.id, pm.menu_id FROM sys_role r
  JOIN sys_tenant t ON t.id = r.tenant_id
  JOIN sys_package_menu pm ON pm.package_id = t.package_id
  WHERE r.code = 'KNOWLEDGE_ADMIN' AND pm.menu_id IN (107, 10308, 212, 21201, 213, 21301)
    AND NOT EXISTS (SELECT 1 FROM sys_role_menu x WHERE x.role_id = r.id AND x.menu_id IN (107, 212, 213));
INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
  SELECT r.id, pm.menu_id FROM sys_role r
  JOIN sys_tenant t ON t.id = r.tenant_id
  JOIN sys_package_menu pm ON pm.package_id = t.package_id
  WHERE r.code = 'MEMBER' AND pm.menu_id IN (107)
    AND NOT EXISTS (SELECT 1 FROM sys_role_menu x WHERE x.role_id = r.id AND x.menu_id IN (107));

-- ============================================================ 5. 文档密级

-- 1 公开 / 2 内部 / 3 机密。角色上配置"最高可见密级"，用户取各角色的最大值；上传者始终能看到自己的文档。
CALL zw_add_column('kb_document', 'security_level', 'security_level TINYINT NOT NULL DEFAULT 2 COMMENT ''密级：1 公开 2 内部 3 机密'' AFTER status');
CALL zw_add_column('sys_role', 'max_security_level', 'max_security_level TINYINT NOT NULL DEFAULT 2 COMMENT ''可见的最高密级'' AFTER data_scope');
CALL zw_add_index('kb_document', 'idx_doc_kb_level', 'KEY idx_doc_kb_level (kb_id, security_level)');
-- 内置角色：租户管理员、知识管理员可见机密；部门负责人、普通成员到内部为止（只在仍是默认值时调整）
UPDATE sys_role SET max_security_level = 3
 WHERE code IN ('TENANT_ADMIN', 'KNOWLEDGE_ADMIN') AND built_in = 1 AND max_security_level = 2;

-- ============================================================ 6. 文档版本、有效期、修订任务、知识缺口

-- 版本：同一份资料的多个版本共享 version_group_id（取第一个版本的 ID）；新版本解析完成后旧版本置为 SUPERSEDED，
-- 不再参与检索，但记录保留，历史回答里的引用仍能打开当时的版本。
CALL zw_add_column('kb_document', 'version_group_id', 'version_group_id BIGINT NULL COMMENT ''版本组（第一个版本的 ID）'' AFTER kb_id');
CALL zw_add_column('kb_document', 'version_no', 'version_no INT NOT NULL DEFAULT 1 COMMENT ''版本号'' AFTER version_group_id');
CALL zw_add_column('kb_document', 'superseded_by', 'superseded_by BIGINT NULL COMMENT ''被哪个新版本取代'' AFTER version_no');
CALL zw_add_column('kb_document', 'expire_at', 'expire_at DATETIME NULL COMMENT ''有效期，过期后不再用于回答'' AFTER security_level');
CALL zw_add_index('kb_document', 'idx_doc_version_group', 'KEY idx_doc_version_group (version_group_id)');
CALL zw_add_index('kb_document', 'idx_doc_expire', 'KEY idx_doc_expire (expire_at)');
UPDATE kb_document SET version_group_id = id WHERE version_group_id IS NULL;

CREATE TABLE IF NOT EXISTS kb_revision_task (
  id           BIGINT       NOT NULL,
  tenant_id    BIGINT       NOT NULL,
  kb_id        BIGINT       NOT NULL,
  document_id  BIGINT       NULL COMMENT '要修订的文档；知识缺口任务为空',
  gap_id       BIGINT       NULL COMMENT '来源的知识缺口',
  title        VARCHAR(200) NOT NULL,
  reason       VARCHAR(32)  NOT NULL COMMENT 'NEGATIVE_FEEDBACK / EXPIRING / EXPIRED / KNOWLEDGE_GAP',
  detail       VARCHAR(1000) NULL,
  status       VARCHAR(16)  NOT NULL DEFAULT 'OPEN' COMMENT 'OPEN / IN_PROGRESS / DONE / CLOSED',
  assignee_id  BIGINT       NOT NULL COMMENT '负责人（默认知识库创建者）',
  creator_id   BIGINT       NULL COMMENT '创建人；系统自动创建为空',
  due_at       DATETIME     NOT NULL,
  escalated    TINYINT      NOT NULL DEFAULT 0 COMMENT '是否已因超期升级给上级',
  resolution   VARCHAR(500) NULL,
  created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  finished_at  DATETIME     NULL,
  PRIMARY KEY (id),
  KEY idx_task_tenant_status (tenant_id, status, due_at),
  KEY idx_task_assignee (assignee_id, status),
  KEY idx_task_document (document_id, reason, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='文档修订任务（差评率高、即将过期、知识缺口）';

CREATE TABLE IF NOT EXISTS kb_gap_question (
  id             BIGINT       NOT NULL,
  tenant_id      BIGINT       NOT NULL,
  kb_id          BIGINT       NOT NULL,
  fingerprint    CHAR(32)     NOT NULL COMMENT '归一化问题的 MD5，同一知识库内相同指纹视为同一个问题',
  question       VARCHAR(500) NOT NULL COMMENT '最近一次的原始提问',
  reason         VARCHAR(16)  NOT NULL DEFAULT 'NO_HIT' COMMENT 'NO_HIT 没检索到 / NEGATIVE 无引用且被点踩',
  ask_count      INT          NOT NULL DEFAULT 1,
  status         VARCHAR(16)  NOT NULL DEFAULT 'OPEN' COMMENT 'OPEN / TASKED / IGNORED',
  task_id        BIGINT       NULL,
  first_asked_at DATETIME     NOT NULL,
  last_asked_at  DATETIME     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_gap_kb_fingerprint (kb_id, fingerprint),
  KEY idx_gap_tenant_status (tenant_id, status, ask_count)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='知识缺口：知识库答不上来的问题';

-- @@NEXT@@

DROP PROCEDURE IF EXISTS zw_add_column;
DROP PROCEDURE IF EXISTS zw_add_index;
