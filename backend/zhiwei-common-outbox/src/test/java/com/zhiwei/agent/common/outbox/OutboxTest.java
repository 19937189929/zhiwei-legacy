package com.zhiwei.agent.common.outbox;

import tools.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OutboxTest {

    public record SampleEvent(Long tenantId, String documentId) {
    }

    private final OutboxMessageMapper mapper = mock(OutboxMessageMapper.class);
    private final RabbitTemplate rabbit = mock(RabbitTemplate.class);
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final OutboxSender sender = new OutboxSender(mapper, rabbit, objectMapper, new SimpleMeterRegistry());

    @AfterEach
    void clearSync() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private OutboxMessage stored(long id) throws Exception {
        OutboxMessage m = new OutboxMessage();
        m.setId(id);
        m.setExchangeName("agent.direct");
        m.setRoutingKey("ingest.task");
        m.setPayloadType(SampleEvent.class.getName());
        m.setPayload(objectMapper.writeValueAsString(new SampleEvent(2L, "9")));
        m.setAttempts(0);
        return m;
    }

    /** 让 convertAndSend 立刻收到 Broker 的 ack / nack。 */
    private void brokerReplies(boolean ack) {
        doAnswer(inv -> {
            CorrelationData cd = inv.getArgument(4);
            cd.getFuture().complete(new CorrelationData.Confirm(ack, ack ? null : "queue full"));
            return null;
        }).when(rabbit).convertAndSend(anyString(), anyString(), any(Object.class), any(MessagePostProcessor.class),
                any(CorrelationData.class));
    }

    @Test
    void ackedMessageIsMarkedSentAndCarriesMessageId() throws Exception {
        when(mapper.claim(eq(7L), any(), any())).thenReturn(1);
        when(mapper.selectById(7L)).thenReturn(stored(7L));
        brokerReplies(true);

        assertThat(sender.trySend(7L)).isTrue();

        verify(mapper).markSent(eq(7L), any());
        verify(rabbit).convertAndSend(eq("agent.direct"), eq("ingest.task"), eq(new SampleEvent(2L, "9")),
                any(MessagePostProcessor.class), any(CorrelationData.class));
    }

    @Test
    void nackSchedulesRetryInsteadOfLosingMessage() throws Exception {
        when(mapper.claim(eq(7L), any(), any())).thenReturn(1);
        when(mapper.selectById(7L)).thenReturn(stored(7L));
        brokerReplies(false);

        assertThat(sender.trySend(7L)).isFalse();

        verify(mapper, never()).markSent(anyLong(), any());
        verify(mapper).markFailed(eq(7L), any(), eq(OutboxSender.MAX_ATTEMPTS), anyString());
    }

    @Test
    void messageClaimedByAnotherSenderIsSkipped() {
        when(mapper.claim(eq(7L), any(), any())).thenReturn(0);

        assertThat(sender.trySend(7L)).isFalse();

        verify(rabbit, never()).convertAndSend(anyString(), anyString(), any(Object.class),
                any(MessagePostProcessor.class), any(CorrelationData.class));
    }

    @Test
    void backoffGrowsExponentiallyAndIsCapped() {
        assertThat(OutboxSender.backoff(1)).isEqualTo(Duration.ofSeconds(2));
        assertThat(OutboxSender.backoff(3)).isEqualTo(Duration.ofSeconds(8));
        assertThat(OutboxSender.backoff(20)).isEqualTo(Duration.ofSeconds(300));
    }

    @Test
    void insideTransactionNothingIsSentBeforeCommit() {
        List<Runnable> submitted = new ArrayList<>();
        OutboxPublisher publisher = new OutboxPublisher(mapper, objectMapper, sender, submitted::add, "zhiwei-knowledge");
        TransactionSynchronizationManager.initSynchronization();

        publisher.publish("agent.direct", "ingest.task", new SampleEvent(2L, "9"));

        // 消息行已经在事务里写入，但提交前不会投递（回滚的话这条消息就当没发生过）
        verify(mapper).insert(any(OutboxMessage.class));
        assertThat(submitted).isEmpty();
        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
            sync.afterCommit();
        }
        assertThat(submitted).hasSize(1);
    }

    @Test
    void outsideTransactionSendsImmediately() {
        List<Runnable> submitted = new ArrayList<>();
        OutboxPublisher publisher = new OutboxPublisher(mapper, objectMapper, sender, submitted::add, "zhiwei-chat");

        publisher.publish("agent.direct", "notice", new SampleEvent(2L, "1"));

        assertThat(submitted).hasSize(1);
        verify(mapper, never()).markFailed(anyLong(), any(), anyInt(), anyString());
    }
}
