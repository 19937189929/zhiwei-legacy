package com.zhiwei.agent.common.redis;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

/**
 * 全项目的 Redis key 规范，所有 key 都在这里生成，禁止业务代码手拼字符串。
 * <p>
 * 统一前缀 {@code zw:}，第二段是业务域（auth / quota / kb / doc / chat / admin / lock），
 * 便于按前缀排查（SCAN zw:quota:*）和在共享 Redis 中与其他系统隔离。
 * <p>
 * 每个 key 的结构、写入方、过期策略都写在方法注释里，这也是面试讲 Redis 用法的索引。
 */
public final class RedisKeys {

    /** 全局前缀。 */
    public static final String PREFIX = "zw:";
    private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;

    private RedisKeys() {
    }

    // ------------------------------------------------------------------ 网关 / 认证

    /** 令牌桶，HASH{tokens, ts}。网关按 IP、对话服务按用户写入；空闲后按 TTL 自动删除。 */
    public static String rateLimit(String scope, String id) {
        return PREFIX + "rl:" + scope + ":" + id;
    }

    /**
     * 访问令牌吊销时间点，STRING = epoch 秒。账号服务在改密、停用、角色变更时写入，
     * TTL = 访问令牌有效期 + 1 分钟（之后旧令牌已自然过期，记录没有意义）。网关据此拒绝 iat 更早的令牌。
     */
    public static String revokedBefore(Long userId) {
        return PREFIX + "auth:revoked:" + userId;
    }

    /** 连续登录失败次数，STRING 计数，窗口 15 分钟（首次失败时设置 TTL）。用户名租户内唯一，所以 key 带租户。 */
    public static String loginFailures(Long tenantId, String username) {
        return PREFIX + "auth:login-fail:" + tenantId + ":" + username;
    }

    /** 账号临时锁定标记，STRING，TTL 即锁定时长。 */
    public static String loginLock(Long tenantId, String username) {
        return PREFIX + "auth:login-lock:" + tenantId + ":" + username;
    }

    // ------------------------------------------------------------------ 授权 / 租户

    /**
     * 用户授权快照，STRING(JSON AuthorizationDto)，TTL 30 分钟。
     * 快照里带着生成时的租户权限版本号，读取时与 {@link #authVersion(Long)} 一起 MGET，不一致就重建。
     */
    public static String authz(Long userId) {
        return PREFIX + "auth:authz:" + AUTHZ_SCHEMA + ":" + userId;
    }

    /**
     * 授权快照的结构版本。AuthorizationDto 增减字段、或权限码的计算规则变化时 +1：旧缓存直接换 key 作废，
     * 否则新代码读到旧 JSON 会把缺失的字段当成默认值（例如可见密级变成 0），并且版本号一致不会触发重算。
     * s3：取消套餐（009），Agent 配置的权限码改为 console:agent:*，企业管理员补齐了原来套餐外的菜单。
     * 升级脚本只改了 MySQL，不改 Redis，旧快照里还是旧权限码，必须靠换 key 作废。
     */
    private static final String AUTHZ_SCHEMA = "s3";

    /**
     * 租户权限版本号，STRING 计数，不过期。角色菜单、用户角色、部门树、菜单启停等任何影响权限的变更都 INCR，
     * 该租户所有用户的快照随即失效——不需要逐个删除用户缓存，也不需要用户重新登录。
     */
    public static String authVersion(Long tenantId) {
        return PREFIX + "auth:ver:" + tenantId;
    }

    /** 租户停用 / 到期标记，STRING，存在即停用。账号服务写入，网关对该租户所有令牌返回 403。 */
    public static String tenantDisabled(Long tenantId) {
        return PREFIX + "tenant:disabled:" + tenantId;
    }

    // ------------------------------------------------------------------ 额度

    /**
     * 进行中的额度预占，HASH{reservationId -> "tokens:expireAtMillis"}。
     * 对话开始前预占、结束后结算或释放；Lua 脚本在每次预占时顺带清理过期的条目，进程崩溃也不会永久占额度。
     */
    public static String quotaReservations(Long userId) {
        return PREFIX + "quota:rsv:" + userId;
    }

    /** 部门级额度预占，HASH 结构同个人级；多级预占 Lua 一次检查并写入个人、各级部门、企业三类 HASH。 */
    public static String deptQuotaReservations(Long deptId) {
        return PREFIX + "quota:rsv:dept:" + deptId;
    }

    /** 企业总池额度预占，HASH 结构同个人级。 */
    public static String tenantQuotaReservations(Long tenantId) {
        return PREFIX + "quota:rsv:tenant:" + tenantId;
    }

    /** 部门 / 企业额度预警去重，STRING，SET NX：每个对象每月每个阈值只提醒一次。 */
    public static String quotaPoolAlert(String scope, Long id, String period, int percent) {
        return PREFIX + "quota:alert:" + scope + ":" + id + ":" + period + ":" + percent;
    }

    /** 额度预警去重，STRING，SET NX，保证每个用户每月每个阈值（80 / 100）只提醒一次。 */
    public static String quotaAlert(Long userId, String period, int percent) {
        return PREFIX + "quota:alert:" + userId + ":" + period + ":" + percent;
    }

    // ------------------------------------------------------------------ 通知

    /** 未读通知数缓存，STRING。写操作后删除（Cache Aside），读时回源 MySQL。 */
    public static String noticeUnread(Long userId) {
        return PREFIX + "notice:unread:" + userId;
    }

    // ------------------------------------------------------------------ 知识库

    /** 知识库摘要缓存（含可检索文档数），STRING(JSON)。文档状态变化、知识库修改 / 删除时删除。 */
    public static String kbSummary(Long kbId) {
        return PREFIX + "kb:summary:" + kbId;
    }

    /**
     * 文档解析进度，HASH{stage, percent, detail, at}，15 分钟过期。AI 服务逐阶段上报，解析回调到达时删除；
     * 只用于列表展示，丢了不影响状态机。
     */
    public static String docParseProgress(Long documentId) {
        return PREFIX + "doc:progress:" + documentId;
    }

    /** 文档统计增量，HASH{"{docId}:cite" / "{docId}:neg" -> 增量}。消费者累加，定时任务批量刷入 MySQL。 */
    public static String docStatDelta() {
        return PREFIX + "doc:stat:delta";
    }

    /** 文档最近一次被引用的时间，HASH{docId -> epoch 毫秒}，与增量一起刷入 MySQL。 */
    public static String docLastCited() {
        return PREFIX + "doc:stat:last-cited";
    }

    /** 某租户某天的文档热度榜，ZSET{docId -> 当天被引用次数}，保留 8 天。 */
    public static String docHot(Long tenantId, LocalDate date) {
        return PREFIX + "doc:hot:" + tenantId + ":" + date.format(DAY);
    }

    /** 某租户最近 N 天热度合并结果，ZUNIONSTORE 生成，缓存 60 秒。 */
    public static String docHotUnion(Long tenantId, int days) {
        return PREFIX + "doc:hot:union:" + tenantId + ":" + days;
    }

    /** 消息幂等键，STRING，SET NX EX 1 天：同一个 eventId 只处理一次。 */
    public static String mqDedup(String consumer, String eventId) {
        return PREFIX + "mq:dedup:" + consumer + ":" + eventId;
    }

    // ------------------------------------------------------------------ 运营后台

    /** 运营看板聚合结果缓存（按租户），STRING(JSON)，30 秒。 */
    public static String adminDashboard(Long tenantId) {
        return PREFIX + "admin:dashboard:" + tenantId;
    }

    /**
     * 管理员当天已发起的导出次数，STRING 计数，当天 23:59:59 过期。
     * 与 sys_export_quota 同时维护：Redis 负责并发原子判断，表负责重启后对账。
     */
    public static String exportQuota(Long userId, LocalDate date) {
        return PREFIX + "export:quota:" + userId + ":" + date.format(DAY);
    }

    // ------------------------------------------------------------------ 布隆过滤器

    /** 布隆过滤器位图，STRING(bitmap)。由业务服务启动时全量构建、定时重建（RENAME 原子替换）。 */
    public static String bloom(String name) {
        return PREFIX + "bloom:" + name;
    }

    // ------------------------------------------------------------------ 分布式锁

    /** 业务锁，STRING = 随机令牌，带 TTL。 */
    public static String lock(String name) {
        return PREFIX + "lock:" + name;
    }
}
