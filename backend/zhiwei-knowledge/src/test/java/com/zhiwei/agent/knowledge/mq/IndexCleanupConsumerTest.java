package com.zhiwei.agent.knowledge.mq;

import com.zhiwei.agent.common.mq.DocumentDeletedEvent;
import com.zhiwei.agent.common.mq.MqConstants;
import com.zhiwei.agent.knowledge.search.DocumentSearchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 全文索引清理：删除成功直接确认；ES 不可用时带上次数进 30 秒延迟队列；重试耗尽后放手给对账，不进消费失败队列。
 */
class IndexCleanupConsumerTest {

    private DocumentSearchService search;
    private RabbitTemplate rabbit;
    private IndexCleanupConsumer consumer;
    private final DocumentDeletedEvent event = new DocumentDeletedEvent("42", "7");

    @BeforeEach
    void setUp() {
        search = mock(DocumentSearchService.class);
        rabbit = mock(RabbitTemplate.class);
        consumer = new IndexCleanupConsumer(search, rabbit);
    }

    @Test
    void deletesIndexAndAcks() {
        consumer.onDeleted(event, message(null));

        verify(search).delete(42L);
        verify(rabbit, never()).convertAndSend(anyString(), anyString(), any(Object.class), any(MessagePostProcessor.class));
    }

    @Test
    void esDownSchedulesDelayedRetryWithNextAttempt() {
        doThrow(new IllegalStateException("ES 不可用")).when(search).delete(42L);

        consumer.onDeleted(event, message(3));

        ArgumentCaptor<MessagePostProcessor> post = ArgumentCaptor.forClass(MessagePostProcessor.class);
        // 走专用的延迟队列，不能用 document.deleted（Python 的删除队列会再收一份）
        verify(rabbit).convertAndSend(eq(MqConstants.EXCHANGE), eq(MqConstants.RK_INDEX_CLEANUP_RETRY), eq(event),
                post.capture());
        Message forwarded = post.getValue().postProcessMessage(new Message(new byte[0], new MessageProperties()));
        assertThat((Object) forwarded.getMessageProperties().getHeader(IndexCleanupConsumer.ATTEMPT_HEADER))
                .isEqualTo(4);
    }

    @Test
    void givesUpAfterMaxAttemptsAndLeavesItToReconciler() {
        doThrow(new IllegalStateException("ES 不可用")).when(search).delete(42L);

        // 不抛出：抛出会进消费失败队列等人工重放
        consumer.onDeleted(event, message(IndexCleanupConsumer.MAX_ATTEMPTS));

        verify(rabbit, never()).convertAndSend(anyString(), anyString(), any(Object.class), any(MessagePostProcessor.class));
    }

    @Test
    void badMessageIsDropped() {
        consumer.onDeleted(new DocumentDeletedEvent("x' or 1=1", "7"), message(null));
        consumer.onDeleted(null, message(null));

        verify(search, never()).delete(anyLong());
    }

    @Test
    void attemptHeaderParsing() {
        assertThat(IndexCleanupConsumer.attemptOf(message(null))).isEqualTo(1);
        assertThat(IndexCleanupConsumer.attemptOf(message(5))).isEqualTo(5);
        Message text = message(null);
        text.getMessageProperties().setHeader(IndexCleanupConsumer.ATTEMPT_HEADER, "7");
        assertThat(IndexCleanupConsumer.attemptOf(text)).isEqualTo(7);
        text.getMessageProperties().setHeader(IndexCleanupConsumer.ATTEMPT_HEADER, "坏值");
        assertThat(IndexCleanupConsumer.attemptOf(text)).isEqualTo(1);
    }

    private static Message message(Integer attempt) {
        MessageProperties properties = new MessageProperties();
        if (attempt != null) {
            properties.setHeader(IndexCleanupConsumer.ATTEMPT_HEADER, attempt);
        }
        return new Message(new byte[0], properties);
    }
}
