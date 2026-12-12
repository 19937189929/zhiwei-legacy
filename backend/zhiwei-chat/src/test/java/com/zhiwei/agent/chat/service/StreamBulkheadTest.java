package com.zhiwei.agent.chat.service;

import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StreamBulkheadTest {

    @Test
    void perUserLimitRejectsThirdStreamAndReleasesPermits() {
        StreamBulkhead bulkhead = new StreamBulkhead(10, 2, new SimpleMeterRegistry());
        bulkhead.acquire(1L);
        bulkhead.acquire(1L);
        assertThatThrownBy(() -> bulkhead.acquire(1L))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
        // 被拒绝的那次不能占用实例名额
        assertThat(bulkhead.activeStreams()).isEqualTo(2);
        bulkhead.release(1L);
        bulkhead.release(1L);
        assertThat(bulkhead.activeStreams()).isZero();
    }

    @Test
    void instanceLimitHoldsUnderConcurrency() throws Exception {
        StreamBulkhead bulkhead = new StreamBulkhead(50, 1, new SimpleMeterRegistry());
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(200);
        AtomicInteger accepted = new AtomicInteger();
        for (int i = 0; i < 200; i++) {
            long userId = i;
            pool.execute(() -> {
                try {
                    start.await();
                    bulkhead.acquire(userId);
                    accepted.incrementAndGet();
                } catch (BizException ignored) {
                    // 503：实例已满
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        done.await();
        pool.shutdown();
        // 200 个不同用户并发进入，信号量保证恰好放行 50 个
        assertThat(accepted.get()).isEqualTo(50);
        assertThat(bulkhead.activeStreams()).isEqualTo(50);
    }
}
