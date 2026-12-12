package com.zhiwei.agent.user.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.context.UserContext;
import com.zhiwei.agent.common.enums.NoticeType;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.mq.MqConstants;
import com.zhiwei.agent.common.mq.NoticeEvent;
import com.zhiwei.agent.common.outbox.OutboxPublisher;
import com.zhiwei.agent.common.redis.RedisKeys;
import com.zhiwei.agent.common.security.AuthorizationService;
import com.zhiwei.agent.common.security.DataScopeFilter;
import com.zhiwei.agent.user.authz.AuthorizationAssembler;
import com.zhiwei.agent.user.dto.SystemDtos.DeptQuotaNode;
import com.zhiwei.agent.user.dto.SystemDtos.PoolView;
import com.zhiwei.agent.user.dto.SystemDtos.QuotaOverview;
import com.zhiwei.agent.user.entity.SysDept;
import com.zhiwei.agent.user.entity.SysDeptQuota;
import com.zhiwei.agent.user.entity.SysRole;
import com.zhiwei.agent.user.entity.SysTenant;
import com.zhiwei.agent.user.entity.SysUser;
import com.zhiwei.agent.user.mapper.QuotaPoolMapper;
import com.zhiwei.agent.user.mapper.SysDeptMapper;
import com.zhiwei.agent.user.mapper.SysDeptQuotaMapper;
import com.zhiwei.agent.user.mapper.SysTenantMapper;
import com.zhiwei.agent.user.mapper.SysUserMapper;
import com.zhiwei.agent.user.mapper.row.IdCount;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 企业 → 部门 → 个人 三级额度池。
 * <p>
 * 产品本身不计费，模型服务由企业自己接入、自己付费；这三级上限是企业管理员给自己设的预算闸门，默认全部不限。
 * <p>
 * <b>口径</b>：部门上限约束"本部门及全部下级部门成员"的用量之和，所以一次提问的用量会累加到部门路径上的每一级
 * （前端组成员提问，前端组、研发中心、示例科技三级的用量都 +N）；企业总池 = sys_tenant.monthly_token_pool，null 表示不限。
 * <p>
 * <b>预占</b>：由 {@link QuotaService#reserveTokens} 把"个人 + 有上限的各级部门 + 企业总池"一起交给 Lua 原子判断，
 * 本类只负责算出这些级别的已用量与上限。<b>结算</b>：{@link #recordUsage} 在个人记账的同一个事务里累加部门与企业用量。
 * <p>
 * <b>分配规则</b>（{@link #setDeptLimit}）：
 * <ul>
 *   <li>只能调整数据范围覆盖的部门；不是全租户范围的人不能调整自己所在部门的额度（部门负责人不能给自己加额度，只能往下分）；</li>
 *   <li>同一个上级下所有子部门的上限之和不能超过上级的上限（最近一个有上限的上级，没有就是企业总池）；</li>
 *   <li>部门上限不能低于它的直属子部门上限之和（不能把已经分出去的额度收回到负数）。</li>
 * </ul>
 */
@Service
public class TenantQuotaService {

    private static final Logger log = LoggerFactory.getLogger(TenantQuotaService.class);
    private static final Duration ALERT_TTL = Duration.ofDays(40);

    /** 预占的一级：Redis 预占 HASH、本月已用、上限、提示语。 */
    public record Level(String key, long used, long limit, String label) {
    }

    private final SysDeptMapper deptMapper;
    private final SysDeptQuotaMapper deptQuotaMapper;
    private final QuotaPoolMapper poolMapper;
    private final SysTenantMapper tenantMapper;
    private final SysUserMapper userMapper;
    private final StringRedisTemplate redis;
    private final OutboxPublisher outbox;
    private final AuthorizationService authorizationService;

    public TenantQuotaService(SysDeptMapper deptMapper, SysDeptQuotaMapper deptQuotaMapper, QuotaPoolMapper poolMapper,
                              SysTenantMapper tenantMapper, SysUserMapper userMapper, StringRedisTemplate redis, OutboxPublisher outbox,
                              AuthorizationService authorizationService) {
        this.deptMapper = deptMapper;
        this.deptQuotaMapper = deptQuotaMapper;
        this.poolMapper = poolMapper;
        this.tenantMapper = tenantMapper;
        this.userMapper = userMapper;
        this.redis = redis;
        this.outbox = outbox;
        this.authorizationService = authorizationService;
    }

    // ------------------------------------------------------------------ 预占 / 结算

    /** 部门与企业两类需要检查的级别（只包含设置了上限的部门；企业总池不限时不包含企业级）。 */
    public List<Level> poolLevels(SysUser user) {
        return TenantContext.callAs(user.getTenantId(), () -> {
            List<Level> levels = new ArrayList<>();
            String period = currentPeriod();
            List<SysDept> chain = deptChain(user);
            if (!chain.isEmpty()) {
                List<Long> ids = chain.stream().map(SysDept::getId).toList();
                Map<Long, Long> limits = deptQuotaMapper.selectList(Wrappers.<SysDeptQuota>lambdaQuery()
                                .in(SysDeptQuota::getDeptId, ids)).stream()
                        .collect(Collectors.toMap(SysDeptQuota::getDeptId, SysDeptQuota::getMonthlyLimit));
                if (!limits.isEmpty()) {
                    Map<Long, Long> used = toMap(poolMapper.selectDeptUsage(limits.keySet(), period));
                    for (SysDept dept : chain) {
                        Long limit = limits.get(dept.getId());
                        if (limit != null) {
                            levels.add(new Level(RedisKeys.deptQuotaReservations(dept.getId()),
                                    used.getOrDefault(dept.getId(), 0L), limit,
                                    "部门「" + dept.getName() + "」本月 Token 额度已用完，请联系部门负责人调整"));
                        }
                    }
                }
            }
            long pool = tenantPool(user.getTenantId());
            if (pool > 0) {
                levels.add(new Level(RedisKeys.tenantQuotaReservations(user.getTenantId()),
                        poolMapper.selectTenantUsage(user.getTenantId(), period), pool,
                        "企业本月 Token 总额度已用完，请联系企业管理员调整"));
            }
            return levels;
        });
    }

    /** 释放预占时要清理的全部 HASH：整条部门路径 + 企业（不判断是否有上限，HDEL 不存在的 field 没有副作用）。 */
    public List<String> reservationKeys(SysUser user) {
        return TenantContext.callAs(user.getTenantId(), () -> {
            List<String> keys = new ArrayList<>();
            deptChain(user).forEach(d -> keys.add(RedisKeys.deptQuotaReservations(d.getId())));
            keys.add(RedisKeys.tenantQuotaReservations(user.getTenantId()));
            return keys;
        });
    }

    /**
     * 结算：部门路径上每一级、企业总池各累加用量，然后检查是否越过 80% / 100% 阈值并提醒。
     * 与个人记账在同一个事务里调用。
     */
    public void recordUsage(SysUser user, long tokens) {
        if (tokens <= 0) {
            return;
        }
        TenantContext.runAs(user.getTenantId(), () -> {
            String period = currentPeriod();
            List<SysDept> chain = deptChain(user);
            if (!chain.isEmpty()) {
                poolMapper.addDeptUsage(user.getTenantId(), chain.stream().map(SysDept::getId).toList(), period, tokens);
            }
            poolMapper.addTenantUsage(user.getTenantId(), period, tokens);
            try {
                alertIfNeeded(user, chain, period);
            } catch (Exception e) {
                log.warn("quota pool alert failed tenant={}", user.getTenantId(), e);
            }
        });
    }

    // ------------------------------------------------------------------ 控制台

    /** 额度管理页：企业总池 + 部门树（按操作人数据范围裁剪）。 */
    public QuotaOverview overview() {
        Long tenantId = TenantContext.require();
        String period = currentPeriod();
        long pool = tenantPool(tenantId);
        long used = poolMapper.selectTenantUsage(tenantId, period);
        Map<Long, Long> usage = toMap(poolMapper.selectTenantDeptUsage(period));
        Map<Long, Long> limits = deptQuotaMapper.selectList(null).stream()
                .collect(Collectors.toMap(SysDeptQuota::getDeptId, SysDeptQuota::getMonthlyLimit));
        DataScopeFilter scope = authorizationService.dataScope();
        List<SysDept> depts = deptMapper.selectList(Wrappers.<SysDept>lambdaQuery()
                .orderByAsc(SysDept::getSort).orderByAsc(SysDept::getId));
        List<SysDept> visible = depts.stream().filter(d -> scope.coversDept(d.getId())).toList();
        Set<Long> visibleIds = visible.stream().map(SysDept::getId).collect(Collectors.toSet());
        Map<Long, List<SysDept>> byParent = visible.stream()
                .collect(Collectors.groupingBy(SysDept::getParentId, LinkedHashMap::new, Collectors.toList()));
        // 可见范围的"根"：上级不在可见范围里的部门（部门负责人看到的是自己那棵子树）
        List<DeptQuotaNode> roots = visible.stream()
                .filter(d -> !visibleIds.contains(d.getParentId()))
                .map(d -> node(d, byParent, usage, limits))
                .toList();
        return new QuotaOverview(period, new PoolView(pool, used, pool <= 0, percent(used, pool)), roots,
                !scope.isAll() && authorizationService.current().deptId() != null
                        ? String.valueOf(authorizationService.current().deptId()) : null);
    }

    /**
     * 设置企业每月总额度；null 表示不限。
     * 只有数据范围是"全企业"的管理员能改（部门负责人也有 console:quota:edit，但只能往下分自己部门的额度）；
     * 新总额度不能低于已经直接分给各部门的额度之和。
     *
     * @throws BizException 400 低于已分配的部门额度；403 不是全企业数据范围
     */
    @Transactional(rollbackFor = Exception.class)
    public void setTenantPool(Long pool) {
        Long tenantId = TenantContext.require();
        if (!authorizationService.dataScope().isAll()) {
            throw BizException.forbidden("只有企业管理员可以调整企业总额度");
        }
        if (pool != null && pool <= 0) {
            throw BizException.badRequest("总额度至少为 1，不限请留空");
        }
        // 与部门额度分配共用租户行锁：避免"刚分出一个部门额度、同时调低总额度"各自校验都通过
        tenantMapper.lockForUpdate(tenantId);
        if (pool != null) {
            Map<Long, Long> limits = deptQuotaMapper.selectList(null).stream()
                    .collect(Collectors.toMap(SysDeptQuota::getDeptId, SysDeptQuota::getMonthlyLimit));
            List<SysDept> all = deptMapper.selectList(null);
            long allocated = allocatedFromPool(limits, all,
                    all.stream().collect(Collectors.toMap(SysDept::getId, Function.identity())));
            if (pool < allocated) {
                throw BizException.badRequest("不能低于已分配给部门的额度（" + allocated + "）");
            }
        }
        tenantMapper.update(null, Wrappers.<SysTenant>lambdaUpdate()
                .set(SysTenant::getMonthlyTokenPool, pool)
                .eq(SysTenant::getId, tenantId));
        log.info("tenant {} monthly token pool -> {}", tenantId, pool == null ? "unlimited" : pool);
    }

    /**
     * 直接占用企业总池的部门额度：按 {@link #validateAllocation} 的规则，一个部门的"上级容量"是最近一个有上限的上级，
     * 没有就是企业总池。所以上级链上都没有上限的那些部门，按同一个上级分组，每组之和都必须不超过总池，取最大的一组。
     */
    static long allocatedFromPool(Map<Long, Long> limits, List<SysDept> all, Map<Long, SysDept> byId) {
        Map<Long, Long> byParent = new HashMap<>();
        for (SysDept dept : all) {
            Long limit = limits.get(dept.getId());
            if (limit == null || hasLimitedAncestor(dept, limits, byId)) {
                continue;
            }
            byParent.merge(dept.getParentId(), limit, Long::sum);
        }
        return byParent.values().stream().mapToLong(Long::longValue).max().orElse(0);
    }

    private static boolean hasLimitedAncestor(SysDept dept, Map<Long, Long> limits, Map<Long, SysDept> byId) {
        SysDept cursor = byId.get(dept.getParentId());
        while (cursor != null) {
            if (limits.containsKey(cursor.getId())) {
                return true;
            }
            cursor = byId.get(cursor.getParentId());
        }
        return false;
    }

    /**
     * 设置部门上限；limit 为 null 表示取消单独限制。
     *
     * @throws BizException 400 违反分配规则；403 不在管理范围内或调整自己所在部门
     */
    @Transactional(rollbackFor = Exception.class)
    public void setDeptLimit(Long deptId, Long limit) {
        Long tenantId = TenantContext.require();
        // 锁租户行：同一企业的额度分配串行执行。否则两个管理员同时给同一上级下的两个部门分额度，
        // 各自校验都通过，合起来超过上级的额度
        tenantMapper.lockForUpdate(tenantId);
        SysDept dept = deptMapper.selectById(deptId);
        if (dept == null) {
            throw BizException.notFound("部门不存在");
        }
        DataScopeFilter scope = authorizationService.dataScope();
        if (!scope.coversDept(deptId)) {
            throw BizException.forbidden("该部门不在你的管理范围内");
        }
        if (!scope.isAll() && deptId.equals(authorizationService.current().deptId())) {
            throw BizException.forbidden("不能调整自己所在部门的额度，请联系上级分配");
        }
        if (limit == null) {
            deptQuotaMapper.deleteById(deptId);
            return;
        }
        if (limit < 0) {
            throw BizException.badRequest("额度不能为负数");
        }
        Map<Long, Long> limits = deptQuotaMapper.selectList(null).stream()
                .collect(Collectors.toMap(SysDeptQuota::getDeptId, SysDeptQuota::getMonthlyLimit));
        List<SysDept> all = deptMapper.selectList(null);
        Map<Long, SysDept> byId = all.stream().collect(Collectors.toMap(SysDept::getId, Function.identity()));
        validateAllocation(dept, limit, limits, all, byId, tenantPool(tenantId));

        SysDeptQuota quota = new SysDeptQuota();
        quota.setDeptId(deptId);
        quota.setTenantId(tenantId);
        quota.setMonthlyLimit(limit);
        quota.setUpdatedBy(UserContext.requireUserId());
        if (deptQuotaMapper.selectById(deptId) == null) {
            deptQuotaMapper.insert(quota);
        } else {
            deptQuotaMapper.updateById(quota);
        }
    }

    /**
     * 分配规则校验（纯计算，便于单测）。
     *
     * @param pool 企业总池，0 表示不限
     */
    static void validateAllocation(SysDept dept, long limit, Map<Long, Long> limits, List<SysDept> all,
                                   Map<Long, SysDept> byId, long pool) {
        // 1. 上级容量：最近一个有上限的上级，没有就是企业总池
        Long parentCap = null;
        String parentName = "企业总池";
        SysDept cursor = byId.get(dept.getParentId());
        while (cursor != null) {
            if (limits.containsKey(cursor.getId())) {
                parentCap = limits.get(cursor.getId());
                parentName = "上级部门「" + cursor.getName() + "」";
                break;
            }
            cursor = byId.get(cursor.getParentId());
        }
        if (parentCap == null && pool > 0) {
            parentCap = pool;
        }
        if (parentCap != null) {
            long siblings = all.stream()
                    .filter(d -> Objects.equals(d.getParentId(), dept.getParentId()) && !d.getId().equals(dept.getId()))
                    .mapToLong(d -> limits.getOrDefault(d.getId(), 0L))
                    .sum();
            if (siblings + limit > parentCap) {
                throw BizException.badRequest("超出" + parentName + "可分配的额度：上限 " + parentCap
                        + "，同级已分配 " + siblings);
            }
        }
        // 2. 不能低于已经分给直属子部门的额度
        long children = all.stream()
                .filter(d -> Objects.equals(d.getParentId(), dept.getId()))
                .mapToLong(d -> limits.getOrDefault(d.getId(), 0L))
                .sum();
        if (limit < children) {
            throw BizException.badRequest("不能低于已分配给下级部门的额度（" + children + "）");
        }
    }

    /** 企业总池（企业管理员设置的内部上限）；没有设置时返回 0，表示不限。 */
    public long tenantPool(Long tenantId) {
        SysTenant tenant = tenantMapper.selectById(tenantId);
        return tenant == null || tenant.getMonthlyTokenPool() == null ? 0 : tenant.getMonthlyTokenPool();
    }

    // ------------------------------------------------------------------ 内部

    private DeptQuotaNode node(SysDept d, Map<Long, List<SysDept>> byParent, Map<Long, Long> usage,
                               Map<Long, Long> limits) {
        long used = usage.getOrDefault(d.getId(), 0L);
        Long limit = limits.get(d.getId());
        List<DeptQuotaNode> children = byParent.getOrDefault(d.getId(), List.of()).stream()
                .map(c -> node(c, byParent, usage, limits)).toList();
        return new DeptQuotaNode(String.valueOf(d.getId()), String.valueOf(d.getParentId()), d.getName(), limit, used,
                limit == null ? null : percent(used, limit), children);
    }

    /** 用户所在部门的路径（根 → 本部门），没有部门时为空。 */
    private List<SysDept> deptChain(SysUser user) {
        if (user.getDeptId() == null) {
            return List.of();
        }
        SysDept dept = deptMapper.selectById(user.getDeptId());
        List<Long> ids = AuthorizationAssembler.pathIdsOf(dept);
        if (ids.isEmpty()) {
            return List.of();
        }
        return AuthorizationAssembler.orderBy(ids, deptMapper.selectBatchIds(ids));
    }

    /** 企业总池与各级有上限的部门越过 80% / 100% 时提醒一次（企业提醒管理员，部门提醒负责人）。 */
    private void alertIfNeeded(SysUser user, List<SysDept> chain, String period) {
        long pool = tenantPool(user.getTenantId());
        if (pool > 0) {
            long used = poolMapper.selectTenantUsage(user.getTenantId(), period);
            int threshold = threshold(used, pool);
            if (threshold > 0 && firstAlert("tenant", user.getTenantId(), period, threshold)) {
                String content = threshold == 100 ? "企业本月 Token 总额度已用完，成员将无法继续提问，如需继续使用请在额度管理里调整企业总额度。"
                        : "企业本月 Token 总额度已使用 " + percent(used, pool) + "%（" + used + "/" + pool + "）。";
                for (Long adminId : userMapper.selectActiveUserIdsByRoleCode(user.getTenantId(), SysRole.TENANT_ADMIN)) {
                    notify(user.getTenantId(), adminId, "企业额度提醒", content);
                }
            }
        }
        if (chain.isEmpty()) {
            return;
        }
        Map<Long, Long> limits = deptQuotaMapper.selectList(Wrappers.<SysDeptQuota>lambdaQuery()
                        .in(SysDeptQuota::getDeptId, chain.stream().map(SysDept::getId).toList())).stream()
                .collect(Collectors.toMap(SysDeptQuota::getDeptId, SysDeptQuota::getMonthlyLimit));
        if (limits.isEmpty()) {
            return;
        }
        Map<Long, Long> used = toMap(poolMapper.selectDeptUsage(limits.keySet(), period));
        for (SysDept dept : chain) {
            Long limit = limits.get(dept.getId());
            if (limit == null || limit <= 0 || dept.getLeaderId() == null) {
                continue;
            }
            long deptUsed = used.getOrDefault(dept.getId(), 0L);
            int threshold = threshold(deptUsed, limit);
            if (threshold > 0 && firstAlert("dept", dept.getId(), period, threshold)) {
                notify(user.getTenantId(), dept.getLeaderId(), "部门额度提醒",
                        "部门「" + dept.getName() + "」本月 Token 额度已使用 " + percent(deptUsed, limit) + "%（"
                                + deptUsed + "/" + limit + "）。");
            }
        }
    }

    private boolean firstAlert(String scope, Long id, String period, int threshold) {
        try {
            return Boolean.TRUE.equals(redis.opsForValue()
                    .setIfAbsent(RedisKeys.quotaPoolAlert(scope, id, period, threshold), "1", ALERT_TTL));
        } catch (Exception e) {
            return false;
        }
    }

    private void notify(Long tenantId, Long userId, String title, String content) {
        outbox.publish(MqConstants.EXCHANGE, MqConstants.RK_NOTICE,
                NoticeEvent.toUser(tenantId, String.valueOf(userId), NoticeType.QUOTA.name(), title, content));
    }

    static int threshold(long used, long limit) {
        if (limit <= 0) {
            return 0;
        }
        return used >= limit ? 100 : used * 100 >= limit * 80L ? 80 : 0;
    }

    static int percent(long used, long limit) {
        return limit <= 0 ? 0 : (int) Math.min(999, used * 100 / limit);
    }

    private static Map<Long, Long> toMap(List<IdCount> rows) {
        Map<Long, Long> map = new HashMap<>();
        rows.forEach(r -> map.put(r.getId(), r.getCnt()));
        return map;
    }

    static String currentPeriod() {
        return YearMonth.now().toString();
    }
}
