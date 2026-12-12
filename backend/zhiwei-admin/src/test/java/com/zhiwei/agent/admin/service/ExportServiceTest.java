package com.zhiwei.agent.admin.service;

import com.zhiwei.agent.common.context.TenantContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import com.zhiwei.agent.admin.entity.ExportQuota;
import com.zhiwei.agent.common.mq.ExportTaskEvent;
import tools.jackson.databind.ObjectMapper;
import com.zhiwei.agent.admin.dto.ExportTaskView;
import com.zhiwei.agent.admin.entity.ExportTask;
import com.zhiwei.agent.admin.mapper.ExportQuotaMapper;
import com.zhiwei.agent.admin.mapper.ExportTaskMapper;
import com.zhiwei.agent.api.feign.ChatInternalClient;
import com.zhiwei.agent.api.feign.UserInternalClient;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.storage.ObjectStorage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import com.zhiwei.agent.common.outbox.OutboxPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExportServiceTest {

    private final ExportTaskMapper taskMapper = mock(ExportTaskMapper.class);
    private final ExportQuotaMapper quotaMapper = mock(ExportQuotaMapper.class);
    private final OutboxPublisher outbox = mock(OutboxPublisher.class);
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> valueOps = mock(ValueOperations.class);
    private final ExportService service = new ExportService(taskMapper, quotaMapper,
            mock(ChatInternalClient.class), mock(UserInternalClient.class), outbox, objectMapper,
            mock(ObjectStorage.class), redis, 5, org.springframework.transaction.support.TransactionOperations.withoutTransaction());

    ExportServiceTest() {
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.increment(anyString())).thenReturn(1L);
    }

    @BeforeEach
    void enterTenant() {
        TenantContext.set(2L);
    }

    @AfterEach
    void leaveTenant() {
        TenantContext.clear();
    }

    @Test
    void exportEventCarriesTenantForTheConsumer() {
        service.create(1L, "2026-11-01", "2026-11-30");

        // 导出消费者运行在系统上下文，只能靠消息里的租户把报表限定在本企业
        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(outbox).publish(anyString(), anyString(), event.capture());
        assertThat(((ExportTaskEvent) event.getValue()).tenantId()).isEqualTo(2L);
    }

    @Test
    void createStoresParamsThatCanBeReadBack() throws Exception {
        ExportTaskView view = service.create(1L, "2026-11-01", "2026-11-30");

        ArgumentCaptor<ExportTask> saved = ArgumentCaptor.forClass(ExportTask.class);
        verify(taskMapper).insert(saved.capture());
        ExportService.UsageExportParams params =
                objectMapper.readValue(saved.getValue().getParams(), ExportService.UsageExportParams.class);
        assertThat(params.start()).isEqualTo("2026-11-01");
        assertThat(params.end()).isEqualTo("2026-11-30");
        assertThat(view.status()).isEqualTo("PENDING");
        assertThat(view.type()).isEqualTo("USAGE");
        // 每次创建都要在 sys_export_quota 里累计次数，重启后仍能对账
        verify(quotaMapper).increment(any(Long.class), any(Long.class), any());
    }

    @Test
    void endBeforeStartIsRejected() {
        assertThatThrownBy(() -> service.create(1L, "2026-11-30", "2026-11-01"))
                .isInstanceOf(BizException.class);
    }

    @Test
    void taskIsCreatedEvenWhenMessagePersistedForLaterDelivery() {
        // 以前 MQ 不可用会让创建直接失败；现在消息先写进事务消息表，由中继投递，接口照常返回 PENDING
        ExportTaskView view = service.create(1L, null, null);

        assertThat(view.status()).isEqualTo("PENDING");
        verify(outbox).publish(anyString(), anyString(), any(Object.class));
        verify(taskMapper, never()).updateById(any(ExportTask.class));
    }

    @Test
    void dailyLimitRejectsAfterFivePerDay() {
        ExportQuota used = new ExportQuota();
        used.setUsedCount(5);
        when(quotaMapper.selectOne(any())).thenReturn(used);

        assertThatThrownBy(() -> service.create(1L, null, null)).isInstanceOf(BizException.class);
    }
}
