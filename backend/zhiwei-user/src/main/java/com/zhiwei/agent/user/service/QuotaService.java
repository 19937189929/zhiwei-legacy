package com.zhiwei.agent.user.service;

import com.zhiwei.agent.user.mapper.QuotaPoolMapper;
import com.zhiwei.agent.common.mq.QuotaSettleEvent;
import com.zhiwei.agent.common.db.tx.AfterCommit;
import com.zhiwei.agent.common.outbox.OutboxPublisher;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.api.dto.UserQuotaDto;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.enums.NoticeType;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.common.mq.MqConstants;
import com.zhiwei.agent.common.mq.NoticeEvent;
import com.zhiwei.agent.common.redis.RedisKeys;
import com.zhiwei.agent.user.entity.SysUser;
import com.zhiwei.agent.user.entity.UserQuota;
import com.zhiwei.agent.user.mapper.SysUserMapper;
import com.zhiwei.agent.user.mapper.UserQuotaMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scripting.support.ResourceScriptSource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.YearMonth;
import java.util.Collection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 配额服务：月度 Token 额度与文档存储空间。
 * <p>
 * 产品本身不计费：额度是企业管理员给成员设的内部上限，默认不限（null），只有单独设置过的成员才受限；
 * Token 上限设为 0 表示暂停该成员提问。
 * <p>
 * 扣减与存储预占都必须是原子的：先查后改在并发场景下会超卖，这里用单条 UPDATE 完成判断与累加。
 * Redis 在额度链路里只承担两件事——并发预占（对话前）与预警去重——都不是最终账本，
 * Redis 不可用时降级放行，最终以 MySQL 的记账为准。
 */
@Service
public class QuotaService {

    private static final Logger log = LoggerFactory.getLogger(QuotaService.class);
    /** 单条预占的有效期：回答正常应在 2 分钟内结束，超时未结算的预占视为放弃。 */
    private static final long RESERVE_TTL_MILLIS = 120_000L;
    /** 预占 HASH 的空闲过期时间，比单条有效期长，保证同一用户连续提问时条目不会被整体清空。 */
    private static final long RESERVE_HASH_TTL_MILLIS = 600_000L;
    /** 预警去重 key 的保留时间：覆盖一个自然月即可，40 天足以跨过月末。 */
    private static final Duration ALERT_TTL = Duration.ofDays(40);

    private final UserQuotaMapper quotaMapper;
    private final SysUserMapper userMapper;
    private final StringRedisTemplate redis;
    private final OutboxPublisher outbox;
    private final TenantQuotaService tenantQuota;
    private final QuotaPoolMapper poolMapper;
    /** 额度预占脚本，见 resources/lua/quota_reserve.lua。 */
    private final DefaultRedisScript<Long> reservationScript;

    public QuotaService(UserQuotaMapper quotaMapper, SysUserMapper userMapper,
                        StringRedisTemplate redis,
                        OutboxPublisher outbox,
                        TenantQuotaService tenantQuota,
                        QuotaPoolMapper poolMapper) {
        this.tenantQuota = tenantQuota;
        this.poolMapper = poolMapper;
        this.quotaMapper = quotaMapper;
        this.userMapper = userMapper;
        this.redis = redis;
        this.outbox = outbox;
        this.reservationScript = new DefaultRedisScript<>();
        this.reservationScript.setScriptSource(
                new ResourceScriptSource(new ClassPathResource("lua/quota_reserve.lua")));
        this.reservationScript.setResultType(Long.class);
    }

    /**
     * 确保用户有一条额度记录，没有就创建（Token 与存储都不限）。
     * 注册、种子账号时调用；查询和扣减前也会调用，兼容额度功能上线前就已存在的老账号。
     */
    public void ensureQuota(Long userId) {
        ensureQuota(userId, null);
    }

    /**
     * 初始化额度记录：Token 与存储都不限，企业管理员可以在用户管理里单独设置上限。
     * <p>
     * user_quota.tenant_id 没有默认值：有租户上下文时由拦截器补列；系统上下文（MQ、启动任务）里
     * 必须显式给出，这里按"参数 → 上下文 → 查账号"的顺序确定。
     *
     * @param tenantId 账号所属租户，可为 null
     */
    public void ensureQuota(Long userId, Long tenantId) {
        if (findQuota(userId) != null) {
            return;
        }
        Long resolvedTenant = tenantId != null ? tenantId : TenantContext.get();
        if (resolvedTenant == null) {
            SysUser user = userMapper.selectById(userId);
            resolvedTenant = user == null ? null : user.getTenantId();
        }
        UserQuota quota = new UserQuota();
        quota.setTenantId(resolvedTenant);
        quota.setUserId(userId);
        quota.setPeriod(currentPeriod());
        quota.setMonthlyLimit(null);
        quota.setUsedTokens(0L);
        quota.setStorageLimitBytes(null);
        quota.setUsedStorageBytes(0L);
        try {
            quotaMapper.insert(quota);
        } catch (DuplicateKeyException ignored) {
            // 并发初始化：唯一索引兜底，另一条已经插入
        }
    }

    /** 当前额度快照，已用量按本月口径换算（跨月未扣减时为 0）。 */
    public UserQuotaDto snapshot(Long userId) {
        ensureQuota(userId);
        return toDto(findQuota(userId));
    }

    /**
     * 记录本次对话消耗的 Token，返回记账后的额度快照。
     * <p>
     * 对话开始前只做预占检查，结束后按实际消耗记账：流式中断、生成失败的回答不会让用户白扣额度。
     * 记账本身不受上限约束，已经消耗的 Token 一定会计入，见 UserQuotaMapper.deduct。
     */
    @Transactional(rollbackFor = Exception.class)
    public UserQuotaDto deduct(Long userId, long tokens) {
        return doDeduct(userId, tokens);
    }

    /**
     * 记账本体（个人 + 部门路径 + 企业总池），不带事务注解，由调用方保证在事务里执行。
     * 同类内部调用 {@link #deduct} 时 {@code @Transactional} 不生效（Spring 代理拦截不到自调用），
     * 原来 settleReservation 调 deduct，三次写入实际上各自提交。
     */
    private UserQuotaDto doDeduct(Long userId, long tokens) {
        if (tokens <= 0) {
            return snapshot(userId);
        }
        ensureQuota(userId);
        if (quotaMapper.deduct(userId, currentPeriod(), tokens) == 0) {
            // ensureQuota 之后仍然更新不到，只可能是额度记录在这期间被删除
            throw new BizException(ErrorCode.INTERNAL_ERROR, "额度记录不存在");
        }
        // 部门路径上每一级、企业总池同步累加（与个人记账同一个事务）
        SysUser user = TenantContext.ignore(() -> userMapper.selectById(userId));
        if (user != null) {
            tenantQuota.recordUsage(user, tokens);
        }
        UserQuota latest = findQuota(userId);
        UserQuotaDto dto = toDto(latest);
        publishQuotaAlert(latest.getTenantId(), userId, dto);
        return dto;
    }

    /**
     * 企业管理员调整月度上限，只改 monthly_limit，不动本月已用量。
     * null 表示不限；允许设为 0，相当于暂停该用户的对话。
     */
    public void updateLimit(Long userId, Long monthlyLimit) {
        if (monthlyLimit != null && monthlyLimit < 0) {
            throw BizException.badRequest("额度不能为负数");
        }
        ensureQuota(userId);
        quotaMapper.update(null, Wrappers.<UserQuota>lambdaUpdate()
                .set(UserQuota::getMonthlyLimit, monthlyLimit)
                .eq(UserQuota::getUserId, userId));
    }

    // ------------------------------------------------------------------ 存储配额

    /**
     * 预占存储空间：判断"已用 + bytes <= 上限"与累加在同一条 UPDATE 内完成，没有检查与写入之间的时间窗。
     * 调用方在上传对象存储前先预占，上传失败时用 {@link #releaseStorage} 归还。
     *
     * @param bytes 本次上传文件的大小
     * @return 预占后的额度快照
     */
    public UserQuotaDto reserveStorage(Long userId, long bytes) {
        if (bytes <= 0) {
            return snapshot(userId);
        }
        ensureQuota(userId);
        // 判断放在 UPDATE 的 WHERE 里而不是先 SELECT：并发上传都基于同一行做原子比较，不会一起超限
        if (quotaMapper.reserveStorage(userId, bytes) == 0) {
            throw new BizException(ErrorCode.STORAGE_EXCEEDED, "存储空间不足，请删除部分文档或联系管理员扩容");
        }
        return toDto(findQuota(userId));
    }

    /**
     * 释放已占用的存储空间（删除文档、上传失败回滚）。
     * 传负数给 addStorage，SQL 里用 GREATEST(0, ...) 兜底，重复释放也不会把计数减成负数。
     */
    public void releaseStorage(Long userId, long bytes) {
        if (bytes <= 0) {
            return;
        }
        ensureQuota(userId);
        quotaMapper.addStorage(userId, -bytes);
    }

    /** 企业管理员调整存储上限，只改上限，不动已用量；null 表示不限。 */
    public void updateStorageLimit(Long userId, Long bytes) {
        if (bytes != null && bytes < 0) {
            throw BizException.badRequest("存储上限不能为负数");
        }
        ensureQuota(userId);
        quotaMapper.update(null, Wrappers.<UserQuota>lambdaUpdate()
                .set(UserQuota::getStorageLimitBytes, bytes)
                .eq(UserQuota::getUserId, userId));
    }

    // ------------------------------------------------------------------ Token 预占

    /**
     * 预占 Token 额度，返回预占 ID。对话开始前调用，结束后用 {@link #settleReservation} 结算。
     * <p>
     * 并发控制：MySQL 已用量由 Java 读出后传给 Lua，脚本再汇总 Redis 中仍有效的预占一起判断。
     * 这样多个请求在同一时刻预占时，看到的是"已用 + 其他请求的预占"，不会各自以为还有全额余额。
     * <p>
     * 降级：Redis 不可用时仍然返回预占 ID 放行（fail-open）。预占只是防止并发超支的优化，
     * 真正的记账在结算时由 MySQL 的原子 UPDATE 完成，放行不会造成账目错误。
     */
    public String reserveTokens(Long userId, int tokens) {
        String reservationId = UUID.randomUUID().toString();
        if (tokens <= 0) {
            return reservationId;
        }
        ensureQuota(userId);
        UserQuota quota = findQuota(userId);
        // 依次是个人、有上限的各级部门（根 → 本部门）、企业总池；不限的级别不参与判断。
        // 不能用"上限 0"表示不限：0 是"暂停提问"，Lua 会照常拒绝
        List<TenantQuotaService.Level> levels = new ArrayList<>();
        if (quota.getMonthlyLimit() != null) {
            levels.add(new TenantQuotaService.Level(RedisKeys.quotaReservations(userId), usedThisPeriod(quota),
                    quota.getMonthlyLimit(), quota.getMonthlyLimit() == 0
                    ? "你的提问权限已被管理员暂停，请联系企业管理员"
                    : "本月个人 Token 额度不足，请等待下月重置或联系管理员"));
        }
        SysUser user = TenantContext.ignore(() -> userMapper.selectById(userId));
        if (user != null) {
            levels.addAll(tenantQuota.poolLevels(user));
        }
        if (levels.isEmpty()) {
            return reservationId;
        }
        List<String> keys = levels.stream().map(TenantQuotaService.Level::key).toList();
        List<String> args = new ArrayList<>(List.of(reservationId, String.valueOf(tokens),
                String.valueOf(System.currentTimeMillis()), String.valueOf(RESERVE_TTL_MILLIS),
                String.valueOf(RESERVE_HASH_TTL_MILLIS)));
        for (TenantQuotaService.Level level : levels) {
            args.add(String.valueOf(level.used()));
            args.add(String.valueOf(level.limit()));
        }
        try {
            Long result = redis.execute(reservationScript, keys, args.toArray());
            if (result != null && result > 0 && result <= levels.size()) {
                throw new BizException(ErrorCode.QUOTA_EXCEEDED, levels.get(result.intValue() - 1).label());
            }
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            log.warn("reserve tokens via redis failed, fall back to allow, userId={}", userId, e);
        }
        return reservationId;
    }

    /**
     * 结算预占（同步接口，兼容旧版本调用方）：按实际消耗记账，实际值大于预占值也照实记录。
     * <p>
     * 顺序是"先记账、提交后再删预占"：原来先删预占再记账，记账失败时预占已经没了、用量也没记上，这次对话等于白用；
     * 现在记账失败时预占还在（最多 2 分钟后过期），提交成功后才删除。
     */
    @Transactional(rollbackFor = Exception.class)
    public void settleReservation(Long userId, String reservationId, long actualTokens) {
        doDeduct(userId, actualTokens);
        AfterCommit.run("remove quota reservation " + reservationId, () -> removeReservation(userId, reservationId));
    }

    /**
     * 按事件结算（对话服务经事务消息表投递）：先写结算记录，主键冲突说明这条回答已经结算过，直接跳过。
     * 结算记录与记账在同一个事务里，消息重复投递、消费重试都不会重复记账——每条回答恰好记账一次。
     *
     * @return true 本次完成了记账；false 已经结算过
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean settle(QuotaSettleEvent event) {
        Long userId = Long.valueOf(event.userId());
        Long messageId = Long.valueOf(event.messageId());
        long tokens = Math.max(0, event.tokens());
        try {
            poolMapper.insertSettlement(messageId, event.tenantId(), userId, event.reservationId(), tokens, currentPeriod());
        } catch (DuplicateKeyException e) {
            // 主键冲突：这条回答已经结算过。MySQL 只回滚这一条语句，事务本身仍可正常提交（这里也没有别的写入）
            log.info("quota settlement ignored, message already settled: {}", messageId);
            return false;
        }
        doDeduct(userId, tokens);
        if (event.reservationId() != null) {
            AfterCommit.run("remove quota reservation " + event.reservationId(),
                    () -> removeReservation(userId, event.reservationId()));
        }
        return true;
    }

    /** 释放预占，不记账。流式回答失败、用户取消时调用。 */
    public void releaseReservation(Long userId, String reservationId) {
        removeReservation(userId, reservationId);
    }

    /**
     * 当前有效预占之和（Token），只用于展示。Redis 不可用时返回 0：
     * 这里不是账本，少显示比让接口失败更合适。
     */
    public long reservedTokens(Long userId) {
        try {
            Map<Object, Object> entries = redis.opsForHash().entries(RedisKeys.quotaReservations(userId));
            long now = System.currentTimeMillis();
            long sum = 0;
            for (Object value : entries.values()) {
                String raw = String.valueOf(value);
                int sep = raw.indexOf(':');
                if (sep <= 0) {
                    continue;
                }
                try {
                    long amount = Long.parseLong(raw.substring(0, sep));
                    long expireAt = Long.parseLong(raw.substring(sep + 1));
                    if (expireAt > now) {
                        sum += amount;
                    }
                } catch (NumberFormatException ignored) {
                    // 脏数据（如人工写错）跳过，不影响其余预占的汇总
                }
            }
            return sum;
        } catch (Exception e) {
            log.warn("read quota reservations failed, userId={}", userId, e);
            return 0;
        }
    }

    // ------------------------------------------------------------------ 查询

    /**
     * 批量查询额度快照，用于用户列表；返回 userId → 快照，没有记录的用户不在 Map 中。
     * 与 snapshot 使用同一个 toDto，已用量同样按本月口径换算，列表与详情显示一致。
     */
    public Map<Long, UserQuotaDto> byUserIds(Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Collections.emptyMap();
        }
        List<UserQuota> quotas = quotaMapper.selectList(Wrappers.<UserQuota>lambdaQuery()
                .in(UserQuota::getUserId, userIds));
        return quotas.stream().collect(Collectors.toMap(UserQuota::getUserId, this::toDto, (a, b) -> a));
    }

    /** 按用户查额度原始记录，可能为 null；usedTokens 未按本月口径换算。 */
    public UserQuota findQuota(Long userId) {
        return quotaMapper.selectOne(Wrappers.<UserQuota>lambdaQuery()
                .eq(UserQuota::getUserId, userId)
                .last("LIMIT 1"));
    }

    // ------------------------------------------------------------------ 预警

    /**
     * 用量达到 80% / 100% 时发一条站内信。用 SET NX 去重：同一用户、同一月份、同一阈值只提醒一次，
     * 否则每一次扣减都会重复发通知。通知失败只记日志，不能影响已经完成的记账。
     */
    private void publishQuotaAlert(Long tenantId, Long userId, UserQuotaDto dto) {
        if (dto.monthlyLimit() == null || dto.monthlyLimit() <= 0) {
            return;
        }
        int percent = (int) Math.floor(dto.usedTokens() * 100.0 / dto.monthlyLimit());
        int threshold = percent >= 100 ? 100 : percent >= 80 ? 80 : 0;
        if (threshold == 0) {
            return;
        }
        try {
            Boolean first = redis.opsForValue().setIfAbsent(
                    RedisKeys.quotaAlert(userId, dto.period(), threshold), "1", ALERT_TTL);
            if (!Boolean.TRUE.equals(first)) {
                return;
            }
            String content = threshold == 100
                    ? "本月 Token 额度已用完，可联系管理员调整额度或等待下月重置。"
                    : "本月 Token 额度已使用 " + percent + "%（" + dto.usedTokens() + "/" + dto.monthlyLimit() + "）。";
            outbox.publish(MqConstants.EXCHANGE, MqConstants.RK_NOTICE,
                    NoticeEvent.toUser(tenantId, String.valueOf(userId), NoticeType.QUOTA.name(), "额度提醒", content));
        } catch (Exception e) {
            log.warn("publish quota alert failed, userId={}, threshold={}", userId, threshold, e);
        }
    }

    /** 删除一条预占；Redis 异常只记日志，最坏情况是这条预占在 2 分钟后自然过期。 */
    private void removeReservation(Long userId, String reservationId) {
        try {
            redis.opsForHash().delete(RedisKeys.quotaReservations(userId), reservationId);
            // 部门 / 企业级的预占用同一个 field，逐级删除；用户部门在预占后变了也没关系，残留条目 2 分钟后自然过期
            SysUser user = TenantContext.ignore(() -> userMapper.selectById(userId));
            if (user != null) {
                for (String key : tenantQuota.reservationKeys(user)) {
                    redis.opsForHash().delete(key, reservationId);
                }
            }
        } catch (Exception e) {
            log.warn("release quota reservation failed, userId={}, reservationId={}", userId, reservationId, e);
        }
    }

    /** 本月已用；记录里的 period 不是本月时按 0 计，与 toDto 口径一致。 */
    private long usedThisPeriod(UserQuota quota) {
        String period = currentPeriod();
        return quota.getUsedTokens() == null || !period.equals(quota.getPeriod()) ? 0 : quota.getUsedTokens();
    }

    /** 转对外 DTO：period 固定输出当前月份；记录里的 period 不是本月时，已用量按 0 计。 */
    private UserQuotaDto toDto(UserQuota quota) {
        String period = currentPeriod();
        long used = usedThisPeriod(quota);
        long storageUsed = quota.getUsedStorageBytes() == null ? 0 : quota.getUsedStorageBytes();
        return new UserQuotaDto(String.valueOf(quota.getUserId()), period, quota.getMonthlyLimit(), used,
                quota.getStorageLimitBytes(), storageUsed);
    }

    /** 当前月份，格式 yyyy-MM，按服务器时区计算。 */
    private String currentPeriod() {
        return YearMonth.now().toString();
    }
}
