package com.zhiwei.agent.common.outbox;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConsumerIdempotencyTest {

    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> ops = mock(ValueOperations.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    ConsumerIdempotencyTest() {
        when(redis.opsForValue()).thenReturn(ops);
    }

    @Test
    void processesFirstDeliveryAndSkipsDuplicates() {
        when(ops.setIfAbsent(anyString(), eq("1"), any(Duration.class))).thenReturn(true, false);
        AtomicInteger runs = new AtomicInteger();
        ConsumerIdempotency.runOnce(redis, "notice", "42", runs::incrementAndGet);
        ConsumerIdempotency.runOnce(redis, "notice", "42", runs::incrementAndGet);
        assertThat(runs).hasValue(1);
    }

    @Test
    void failureRemovesTheMarkerSoTheRetryIsNotSkipped() {
        when(ops.setIfAbsent(anyString(), eq("1"), any(Duration.class))).thenReturn(true);
        assertThatThrownBy(() -> ConsumerIdempotency.runOnce(redis, "notice", "42", () -> {
            throw new IllegalStateException("db down");
        })).isInstanceOf(IllegalStateException.class);
        // 标记必须撤销：否则重投的消息会被当成"已处理"跳过，等于丢消息
        verify(redis).delete("zw:mq:dedup:notice:42");
    }

    @Test
    void redisOutageStillProcessesTheMessage() {
        when(ops.setIfAbsent(anyString(), eq("1"), any(Duration.class))).thenThrow(new RuntimeException("redis down"));
        AtomicInteger runs = new AtomicInteger();
        ConsumerIdempotency.runOnce(redis, "notice", "42", runs::incrementAndGet);
        assertThat(runs).hasValue(1);
        verify(redis, never()).delete(anyString());
    }

    @Test
    void missingEventIdIsProcessedWithoutDedup() {
        AtomicInteger runs = new AtomicInteger();
        ConsumerIdempotency.runOnce(redis, "notice", null, runs::incrementAndGet);
        assertThat(runs).hasValue(1);
        verify(redis, never()).opsForValue();
    }
}
