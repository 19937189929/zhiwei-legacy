package com.zhiwei.agent.user.service;

import com.zhiwei.agent.api.dto.UserQuotaDto;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.common.mq.MqConstants;
import com.zhiwei.agent.common.mq.NoticeEvent;
import com.zhiwei.agent.user.entity.UserQuota;
import com.zhiwei.agent.common.mq.QuotaSettleEvent;
import com.zhiwei.agent.user.mapper.QuotaPoolMapper;
import com.zhiwei.agent.user.mapper.SysUserMapper;
import com.zhiwei.agent.user.mapper.UserQuotaMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import com.zhiwei.agent.common.outbox.OutboxPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.time.YearMonth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * QuotaService 的单元测试：只验证判断逻辑与调用契约，不启动 Spring，也不连 MySQL / Redis。
 */
@ExtendWith(MockitoExtension.class)
class QuotaServiceTest {

    private static final long TOKEN_LIMIT = 200_000L;
    private static final long STORAGE_LIMIT = 104_857_600L;
    private static final Long USER_ID = 1001L;

    @Mock
    private UserQuotaMapper quotaMapper;
    @Mock
    private SysUserMapper userMapper;
    @Mock
    private StringRedisTemplate redis;
    @Mock
    private ValueOperations<String, String> valueOps;
    @Mock
    private OutboxPublisher outbox;
    @Mock
    private TenantQuotaService tenantQuota;
    @Mock
    private QuotaPoolMapper poolMapper;

    private QuotaService quotaService;

    @BeforeEach
    void setUp() {
        quotaService = new QuotaService(quotaMapper, userMapper, redis, outbox, tenantQuota, poolMapper);
    }

    @Test
    void reserveStorageThrowsWhenMapperReportsNoSpace() {
        when(quotaMapper.selectOne(any())).thenReturn(quota(0L, 0L));
        when(quotaMapper.reserveStorage(USER_ID, 5_000L)).thenReturn(0);

        BizException ex = catchThrowableOfType(
                BizException.class, () -> quotaService.reserveStorage(USER_ID, 5_000L));

        assertThat(ex).isNotNull();
        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.STORAGE_EXCEEDED);
        assertThat(ex.getMessage()).contains("存储空间不足");
    }

    @Test
    void releaseStoragePassesNegativeDeltaToMapper() {
        when(quotaMapper.selectOne(any())).thenReturn(quota(0L, 10_000L));

        quotaService.releaseStorage(USER_ID, 100L);

        verify(quotaMapper).addStorage(USER_ID, -100L);
    }

    @Test
    void deductPublishesThresholdNoticeOnlyOnce() {
        // 已用 17 万 / 上限 20 万 = 85%，应触发 80% 档提醒
        when(quotaMapper.selectOne(any())).thenReturn(quota(170_000L, 0L));
        when(quotaMapper.deduct(eq(USER_ID), eq(currentPeriod()), eq(1_000L))).thenReturn(1);
        // 第一次 SET NX 成功，第二次失败：模拟同一用户同一阈值只提醒一次
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenReturn(Boolean.TRUE, Boolean.FALSE);

        quotaService.deduct(USER_ID, 1_000L);
        quotaService.deduct(USER_ID, 1_000L);

        ArgumentCaptor<NoticeEvent> captor = ArgumentCaptor.forClass(NoticeEvent.class);
        verify(outbox, times(1)).publish(
                eq(MqConstants.EXCHANGE), eq(MqConstants.RK_NOTICE), captor.capture());
        NoticeEvent event = captor.getValue();
        assertThat(event.userId()).isEqualTo(String.valueOf(USER_ID));
        // 通知消费者运行在系统上下文，必须靠消息里的租户写库
        assertThat(event.tenantId()).isEqualTo(2L);
        assertThat(event.type()).isEqualTo("QUOTA");
        assertThat(event.content()).contains("85%").contains("170000/200000");
    }

    @Test
    void deductDoesNotPublishBelowThreshold() {
        when(quotaMapper.selectOne(any())).thenReturn(quota(20_000L, 0L));
        when(quotaMapper.deduct(eq(USER_ID), eq(currentPeriod()), eq(1_000L))).thenReturn(1);

        UserQuotaDto dto = quotaService.deduct(USER_ID, 1_000L);

        assertThat(dto.usedTokens()).isEqualTo(20_000L);
        verify(valueOps, never()).setIfAbsent(anyString(), anyString(), any(Duration.class));
        verify(outbox, never()).publish(anyString(), anyString(), any(NoticeEvent.class));
    }

    @Test
    void unlimitedUserIsNeitherReservedNorAlerted() {
        UserQuota unlimited = quota(5_000_000L, 0L);
        unlimited.setMonthlyLimit(null);
        unlimited.setStorageLimitBytes(null);
        when(quotaMapper.selectOne(any())).thenReturn(unlimited);
        when(quotaMapper.deduct(eq(USER_ID), eq(currentPeriod()), eq(1_000L))).thenReturn(1);

        // 个人不限、也没有部门 / 企业上限：不需要走 Lua 预占
        quotaService.reserveTokens(USER_ID, 3_000);
        UserQuotaDto dto = quotaService.deduct(USER_ID, 1_000L);

        verify(redis, never()).execute(any(), anyList(), any(Object[].class));
        assertThat(dto.monthlyLimit()).isNull();
        assertThat(dto.remaining()).isNull();
        assertThat(dto.storageRemaining()).isNull();
        verify(outbox, never()).publish(anyString(), anyString(), any(NoticeEvent.class));
    }

    @Test
    void zeroLimitMeansPausedNotUnlimited() {
        UserQuota paused = quota(0L, 0L);
        paused.setMonthlyLimit(0L);
        when(quotaMapper.selectOne(any())).thenReturn(paused);
        // Lua 返回 1：第 1 级（个人）不足
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(1L);

        BizException ex = catchThrowableOfType(BizException.class, () -> quotaService.reserveTokens(USER_ID, 100));

        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.QUOTA_EXCEEDED);
        assertThat(ex.getMessage()).contains("暂停");
    }

    private static UserQuota quota(long usedTokens, long usedStorage) {
        UserQuota quota = new UserQuota();
        quota.setTenantId(2L);
        quota.setUserId(USER_ID);
        quota.setPeriod(currentPeriod());
        quota.setMonthlyLimit(TOKEN_LIMIT);
        quota.setUsedTokens(usedTokens);
        quota.setStorageLimitBytes(STORAGE_LIMIT);
        quota.setUsedStorageBytes(usedStorage);
        return quota;
    }


    @Test
    void settleSkipsMessagesThatWereAlreadySettled() {
        // 结算记录主键冲突：这条回答已经记过账，重复投递、消费重试都不会再扣
        when(poolMapper.insertSettlement(eq(7L), eq(1L), eq(USER_ID), eq("r1"), eq(300L), anyString()))
                .thenThrow(new org.springframework.dao.DuplicateKeyException("dup"));

        boolean settled = quotaService.settle(new QuotaSettleEvent(1L, String.valueOf(USER_ID), "r1", "7", 300L, 0L));

        assertThat(settled).isFalse();
        verify(quotaMapper, never()).deduct(any(), any(), org.mockito.ArgumentMatchers.anyLong());
        verify(tenantQuota, never()).recordUsage(any(), org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void settleRecordsUsageOnceForANewMessage() {
        when(poolMapper.insertSettlement(eq(8L), eq(1L), eq(USER_ID), eq(null), eq(500L), anyString())).thenReturn(1);
        when(quotaMapper.selectOne(any())).thenReturn(quota(500L, 0L));
        when(quotaMapper.deduct(eq(USER_ID), anyString(), eq(500L))).thenReturn(1);

        boolean settled = quotaService.settle(new QuotaSettleEvent(1L, String.valueOf(USER_ID), null, "8", 500L, 0L));

        assertThat(settled).isTrue();
        verify(quotaMapper, times(1)).deduct(eq(USER_ID), anyString(), eq(500L));
    }

    private static String currentPeriod() {
        return YearMonth.now().toString();
    }
}
