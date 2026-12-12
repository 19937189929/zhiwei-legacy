# 多租户 · 组织 · 角色 · 权限 设计

表结构、权限码、缓存 key、服务间约定以本文为准；接口的请求与响应字段见各服务的 Swagger。

## 1. 模型

```mermaid
erDiagram
    sys_tenant ||--o{ agent_config : "企业自己的 Agent 配置（含模型服务）"
    sys_tenant ||--o{ sys_dept : "组织树"
    sys_tenant ||--o{ sys_role : "角色"
    sys_tenant ||--o{ sys_user : "成员"
    sys_dept ||--o{ sys_user : "所属部门"
    sys_user ||--o{ sys_user_role : ""
    sys_role ||--o{ sys_user_role : ""
    sys_role ||--o{ sys_role_menu : "菜单 / 按钮"
    sys_menu ||--o{ sys_role_menu : ""
    sys_role ||--o{ sys_role_dept : "自定义数据范围"
    sys_dept ||--o{ sys_role_dept : ""
```

| 概念 | 说明 |
| --- | --- |
| 租户 | 一家企业，数据按行级 `tenant_id` 隔离。租户 1 是平台运营方（编码 `zhiwei`），只有它能用「平台管理」菜单；其他企业可用其余全部菜单，成员数、存储不限。 |
| 部门 | 租户内的组织树，`ancestors` 存祖先路径（`0,1,5`），用于"本部门及以下"查询和整棵子树迁移。 |
| 角色 | 租户内定义：菜单 / 按钮（功能权限）+ 数据范围（数据权限）+ 可见密级。内置角色不可删除。 |
| 菜单 | 平台统一定义：目录 D / 菜单 M / 按钮 B，`perm` 是权限码，`scope` 区分工作台 / 控制台 / 平台。 |

用户的权限 = 所有启用角色的菜单并集（非平台租户再去掉 `scope = PLATFORM`）。"平台管理只属于平台运营方"两处保证：分配角色菜单时拒绝（`SysTenant.canUse`），计算权限时 SQL 再过滤一次。

## 2. 租户隔离

- 共享库共享表。MyBatis-Plus `TenantLineInnerInterceptor` 给 SELECT / UPDATE / DELETE 追加 `tenant_id = ?`、给 INSERT 补列，XML 里的复杂 SQL 同样改写。租户表是白名单（`ContextTenantLineHandler.TENANT_TABLES`），新增租户表必须登记。
- 租户 ID 来源：网关从 JWT `tid` 取出写入 `X-Tenant-Id`，`UserContextInterceptor` 放进 `TenantContext`；Feign、线程池、MQ 消息、Python 回调都透传。
- 没有租户上下文 = 系统上下文（定时任务、MQ 消费者、启动任务、按主键的内部回调），不追加租户条件；来自用户请求的链路一定带租户。平台级跨租户功能用 `TenantContext.ignore`。
- 平台级表（不带 `tenant_id`）：`sys_tenant`、`sys_menu`、`sys_user_role`、`sys_role_menu`、`sys_role_dept`、`sys_refresh_token`。
- 用户名在租户内唯一，登录要"企业编码 + 用户名 + 密码"。
- 租户停用 / 到期：账号服务写 `zw:tenant:disabled:{tenantId}`，网关对该租户的令牌立即返回 403，登录和刷新令牌同样拒绝。

## 3. 菜单与权限码

| 菜单（路由） | 菜单权限码 | 按钮权限码 |
| --- | --- | --- |
| **工作台** | | |
| 首页 `/app` | `workspace:home:view` | |
| 对话 `/app/chat` | `chat:conversation:view` | `chat:message:send`、`chat:conversation:delete` |
| 知识库 `/app/knowledge` | `knowledge:base:view` | `knowledge:base:create / edit / delete / share`、`knowledge:document:upload / delete / download / classify`（设置密级） |
| 用量 / 通知 / 个人中心 / 我的任务 | `usage:view`、`notice:view`、`profile:view`、`task:mine:view` | |
| **运营控制台** | | |
| 总览 `/admin` | `console:dashboard:view` | |
| 组织架构 / 用户管理 / 角色管理 | `system:dept:view`、`system:user:view`、`system:role:view` | `system:dept:create / edit / delete`；`system:user:create / edit / quota / reset-password / assign-role`；`system:role:create / edit / delete / assign-menu` |
| 菜单管理 | `system:menu:view` | `platform:menu:edit`（仅平台） |
| 文档运维 / 额度管理 / 用户反馈 / 数据导出 / 审计日志 | `console:document:view`、`console:quota:view`、`console:feedback:view`、`console:export:view`、`console:log:view` | `console:document:reindex`、`console:quota:edit`、`console:feedback:handle`、`console:export:create` |
| 修订任务 / 知识缺口 | `console:task:view`、`console:gap:view` | `console:task:handle`、`console:gap:handle` |
| Agent 配置 | `console:agent:view` | `console:agent:edit` |
| **平台管理** | | |
| 租户管理 | `platform:tenant:view` | `platform:tenant:create / edit / status` |

菜单与按钮的 ID、排序、图标以 `sys_menu` 为准（种子在 `003-tenant-rbac.sql`、`004-reliability-quota-security.sql`）。

## 4. 内置角色

开通租户时按 `RoleTemplate` 生成 4 个角色，菜单 = 模板 ∩ 企业可用菜单：

| 角色 | 菜单 | 数据范围 | 可见密级 |
| --- | --- | --- | --- |
| 租户管理员 `TENANT_ADMIN` | 企业可用的全部菜单 | ALL | 机密 |
| 部门负责人 `DEPT_MANAGER` | 工作台（不含设置密级）+ 总览、组织架构、用户（查看 / 编辑 / 调额度）、文档运维、用户反馈、额度管理（含分配部门额度）、修订任务（含处理） | DEPT_AND_CHILD | 内部 |
| 知识管理员 `KNOWLEDGE_ADMIN` | 工作台 + 文档运维（含重建索引）、用户反馈（含处理）、修订任务、知识缺口（都含处理） | ALL | 机密 |
| 普通成员 `MEMBER` | 工作台（不含共享知识库、设置密级） | SELF | 内部 |

平台超级管理员 = 租户 1 里拥有 `TENANT_ADMIN` 的用户，跳过所有权限校验。角色的可见密级不能高于操作人自己的。

## 5. 数据范围

ALL（全租户）/ DEPT_AND_CHILD（本部门及下级）/ DEPT（仅本部门）/ CUSTOM（`sys_role_dept` 勾选的部门）/ SELF（仅本人）。多个角色取并集，任一为 ALL 即 ALL。作用于：

- 用户管理：只能看到、编辑范围内部门的成员，只能把成员放进范围内的部门；
- 文档运维：只能看到范围内部门的知识库里的文档；
- 知识库：范围覆盖知识库所属部门、且有 `knowledge:base:edit` 时，可以管理别人的知识库；
- 额度：部门额度树按范围裁剪，企业总额度只有全企业范围的管理员能改。

## 6. 知识库可见性与文档密级

两层：可见性决定"能不能看到这个库"，密级决定"库里哪些文档能被看到 / 检索 / 引用"。

| 可见性 | 谁能读（浏览、检索、绑定对话） |
| --- | --- |
| PRIVATE | 仅创建者 |
| DEPT | 所属部门（创建时取创建者部门）及下级部门的成员 |
| TENANT | 全公司 |

- 读：创建者 ∪ 可见性规则 ∪ 数据范围覆盖其部门的管理者。数据范围带来的读权限只在按 ID 访问和运营端文档列表里生效；工作台列表、全文检索、对话的检索范围只看"自己的 + 按可见性共享的"，避免管理者的工作台被下属的个人库淹没。
- 写（编辑、删除、上传 / 删除文档）：创建者，或有 `knowledge:base:edit` 且数据范围覆盖所属部门；改为 DEPT / TENANT 需要 `knowledge:base:share`。
- 密级：1 公开 / 2 内部 / 3 机密，角色规定可见上限，上传者总能看自己的文档。规则只实现在 `KnowledgeAccess.canReadDocument`，在列表 SQL、下载 / 预签名、ES 搜索、Agent 检索排除集合、回答引用五处执行。
- 对话的检索范围：绑定了知识库只查那个库，没有绑定查可读的全部知识库；问答前对话服务向知识服务取范围和"本轮不可见的文档"。
- 删除知识库按真实行数判断是否还有文档（含操作人因密级看不到的），不依赖冗余计数。

## 7. 授权快照与缓存

`AuthorizationDto` 由账号服务计算，其他服务经 `GET /internal/users/{id}/authorization` 获取：`userId、tenantId、deptId、superAdmin、roles、permissions、dataScope、allData、scopeDeptIds、deptPathIds（根 → 本部门，判断"部门可见"）、deptChain、maxSecurityLevel、version`。

- Redis `zw:auth:authz:{userId}` 缓存快照 30 分钟，`zw:auth:ver:{tenantId}` 是租户的权限版本号，一次 `MGET` 取两个，版本不一致就重新加载。任何影响权限的变更（角色菜单 / 数据范围 / 启停、用户角色 / 部门、部门树）都 `INCR` 版本号，菜单启停对所有租户 `INCR`——权限变更立即生效，不用重新登录。
- 快照结构或权限规则变化时升级 key 的结构版本 `RedisKeys.AUTHZ_SCHEMA`，旧快照整体作废。
- 本地 Caffeine 命中时仍 GET 一次版本号核对；Redis 不可用时沿用本地快照。
- 网关只做认证、租户状态、限流、熔断；功能权限由各服务 `@RequirePermission` 校验，数据权限由 `DataScopeFilter` 在 XML 里拼条件。
- Feign 熔断器的执行线程池被替换（`FeignContextPropagationConfiguration`），MDC、用户、租户带到真正发 HTTP 请求的线程，否则下游收不到 `X-Tenant-Id`。

## 8. 接口要点

| 接口 | 权限 | 规则 |
| --- | --- | --- |
| `POST /api/auth/login` | — | 请求带 `tenantCode`（缺省 `zhiwei`） |
| `GET /api/system/auth/me` | 登录即可 | 用户、企业、部门链、角色、权限码、菜单树（只含 D / M、可见且启用、本人拥有的；没有可见子菜单的目录不返回）、数据范围、可见密级 |
| `/api/system/depts` | `system:dept:*` | 只能在范围内的部门下操作；移动时整棵子树的 `ancestors` 一起改写，不能移到自己子树下；有下级或成员时不能删 |
| `/api/system/roles`、`PUT /{id}/menus` | `system:role:*` | 内置角色不能改编码、不能删；仍有成员不能删；非平台租户分配平台菜单返回 400；非超管不能授予自己没有的权限 |
| `/api/system/users` | `system:user:*` | 按数据范围过滤；只有租户管理员 / 超管能授予 `TENANT_ADMIN`；额度两项整体覆盖，null 不限、0 暂停提问；重置密码同时吊销令牌 |
| `/api/system/menus` | `system:menu:view` / `platform:menu:edit` | 返回本租户能用的完整菜单树 |
| `/api/system/tenants` | `platform:tenant:*` | 开通时建根部门、4 个内置角色、管理员账号；租户 1 不能停用 |
| `/api/system/quota/*` | `console:quota:*` | 部门额度树按范围裁剪；企业总额度只有全企业范围的管理员能改 |
| `/api/admin/agent-config` | `console:agent:*` | 本企业的配置，企业 ID 取自登录上下文 |
| `/api/knowledge/documents/{id}/security-level` | `knowledge:document:classify` | 不能设得比自己的可见密级高 |
| `/api/knowledge/tasks`、`/api/knowledge/gaps` | `console:task:*`、`console:gap:*`；我的任务 `task:mine:view` | 状态流转用 CAS，终态不可再变 |

内部接口：`GET /internal/knowledge/bases/{id}/restricted-documents?userId=`（绑定知识库的对话：本轮不可见的文档、可见的机密文档）、`GET /internal/knowledge/search-scope?userId=`（没有绑定的对话：可读的全部知识库及其中不可见的文档）、`GET /internal/users/{id}/leader`（部门负责人，任务超期升级用）、`GET /internal/agent-config/{tenantId}`（AI 服务按企业拉取，密钥是密文）。

所有 Long 型 ID 在 JSON 里序列化为字符串，分页统一 `PageResult { records, total, page, size }`。

## 9. 代码位置

| 位置 | 内容 |
| --- | --- |
| `zhiwei-common` `TenantContext` | 线程内租户；`runAs` / `callAs` 以指定租户执行，`ignore` 临时去掉租户条件 |
| `zhiwei-common-db` `ContextTenantLineHandler` | 租户表白名单与改写规则 |
| `zhiwei-common-security` | `@RequirePermission`、`AuthorizationService`、`DataScopeFilter`、`AuthorizationLoader` |
| `zhiwei-user` `authz/RoleTemplate` | 内置角色模板 |
| `zhiwei-knowledge` `access/KnowledgeAccess` | 知识库读写与文档密级的唯一规则 |
| 网关 | 注入 `X-Tenant-Id`，一次 `MGET` 检查令牌吊销与企业停用 |
| 端到端 | `scripts/e2e_rbac.py`、`e2e_agent_tenant.py`、`e2e_authz_probe.py`（越权探测） |
