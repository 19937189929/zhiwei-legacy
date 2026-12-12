package com.zhiwei.agent.user.service;

import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.common.outbox.OutboxPublisher;
import com.zhiwei.agent.user.entity.SysDept;
import com.zhiwei.agent.user.entity.SysUser;
import com.zhiwei.agent.user.entity.UserQuota;
import com.zhiwei.agent.user.mapper.SysUserMapper;
import com.zhiwei.agent.user.mapper.UserQuotaMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 三级额度池：分配规则、企业总池下限、多级预占的结果映射。
 * 示例：企业总池 1000；研发中心(2003) ─ 前端组(2004) / 后端组(2005)；销售部(2006)。
 */
class TenantQuotaPoolTest {

    private static final List<SysDept> DEPTS = List.of(
            dept(2001L, 0L, "示例科技"), dept(2003L, 2001L, "研发中心"), dept(2004L, 2003L, "前端组"),
            dept(2005L, 2003L, "后端组"), dept(2006L, 2001L, "销售部"));
    private static final Map<Long, SysDept> BY_ID = DEPTS.stream()
            .collect(Collectors.toMap(SysDept::getId, Function.identity()));

    @Test
    void siblingsCannotExceedNearestLimitedParent() {
        Map<Long, Long> limits = Map.of(2003L, 600L, 2005L, 400L);
        // 研发中心 600，后端组已分 400：前端组最多 200
        assertThatCode(() -> TenantQuotaService.validateAllocation(BY_ID.get(2004L), 200, limits, DEPTS, BY_ID, 1000))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> TenantQuotaService.validateAllocation(BY_ID.get(2004L), 201, limits, DEPTS, BY_ID, 1000))
                .isInstanceOf(BizException.class).hasMessageContaining("研发中心");
    }

    @Test
    void topLevelDeptsShareTheTenantPool() {
        Map<Long, Long> limits = Map.of(2003L, 700L);
        assertThatThrownBy(() -> TenantQuotaService.validateAllocation(BY_ID.get(2006L), 301, limits, DEPTS, BY_ID, 1000))
                .isInstanceOf(BizException.class).hasMessageContaining("企业总池");
        // 企业总池不限时只受上级部门约束
        assertThatCode(() -> TenantQuotaService.validateAllocation(BY_ID.get(2006L), 5000, limits, DEPTS, BY_ID, 0))
                .doesNotThrowAnyException();
    }

    @Test
    void cannotShrinkBelowWhatIsAlreadyAllocatedToChildren() {
        Map<Long, Long> limits = Map.of(2004L, 300L, 2005L, 200L);
        assertThatThrownBy(() -> TenantQuotaService.validateAllocation(BY_ID.get(2003L), 499, limits, DEPTS, BY_ID, 1000))
                .isInstanceOf(BizException.class).hasMessageContaining("500");
    }

    @Test
    void thresholdsAt80And100Percent() {
        assertThat(TenantQuotaService.threshold(79, 100)).isZero();
        assertThat(TenantQuotaService.threshold(80, 100)).isEqualTo(80);
        assertThat(TenantQuotaService.threshold(120, 100)).isEqualTo(100);
        assertThat(TenantQuotaService.threshold(10, 0)).isZero();
    }

    @Test
    void tenantPoolMustCoverWhatIsAllocatedDirectlyFromIt() {
        // 研发中心 700、销售部 200 直接占用企业总池；前端组 300 在研发中心名下，不额外占用总池
        Map<Long, Long> limits = Map.of(2003L, 700L, 2006L, 200L, 2004L, 300L);
        assertThat(TenantQuotaService.allocatedFromPool(limits, DEPTS, BY_ID)).isEqualTo(900);
        // 研发中心不限时，前端组、后端组直接占用总池（同一个上级下合计）
        assertThat(TenantQuotaService.allocatedFromPool(Map.of(2004L, 300L, 2005L, 250L, 2006L, 100L), DEPTS, BY_ID))
                .isEqualTo(550);
        assertThat(TenantQuotaService.allocatedFromPool(Map.of(), DEPTS, BY_ID)).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void reservationFailureNamesTheLevelThatRanOut() {
        UserQuotaMapper quotaMapper = mock(UserQuotaMapper.class);
        SysUserMapper userMapper = mock(SysUserMapper.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        TenantQuotaService pool = mock(TenantQuotaService.class);
        QuotaService service = new QuotaService(quotaMapper, userMapper, redis,
                mock(OutboxPublisher.class), pool, mock(com.zhiwei.agent.user.mapper.QuotaPoolMapper.class));
        UserQuota quota = new UserQuota();
        quota.setUserId(9L);
        quota.setPeriod(YearMonth.now().toString());
        quota.setMonthlyLimit(200_000L);
        quota.setUsedTokens(0L);
        when(quotaMapper.selectOne(any())).thenReturn(quota);
        SysUser user = new SysUser();
        user.setId(9L);
        user.setTenantId(2L);
        when(userMapper.selectById(9L)).thenReturn(user);
        when(pool.poolLevels(user)).thenReturn(List.of(
                new TenantQuotaService.Level("zw:quota:rsv:dept:2003", 590, 600, "部门「研发中心」本月 Token 额度已用完"),
                new TenantQuotaService.Level("zw:quota:rsv:tenant:2", 0, 1000, "企业本月 Token 总额度已用完")));
        // Lua 返回 2：第 2 级（研发中心）不足
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(2L);

        BizException ex = catchThrowableOfType(BizException.class, () -> service.reserveTokens(9L, 50));

        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.QUOTA_EXCEEDED);
        assertThat(ex.getMessage()).contains("研发中心");
    }

    private static SysDept dept(Long id, Long parentId, String name) {
        SysDept d = new SysDept();
        d.setId(id);
        d.setParentId(parentId);
        d.setName(name);
        return d;
    }
}
