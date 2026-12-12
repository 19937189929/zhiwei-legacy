package com.zhiwei.agent.common.concurrent;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TokenBucketTest {

    @Test
    void rejectsWhenExhausted() {
        TokenBucket bucket = new TokenBucket(3, 0.01);
        assertThat(bucket.tryAcquire(1)).isTrue();
        assertThat(bucket.tryAcquire(1)).isTrue();
        assertThat(bucket.tryAcquire(1)).isTrue();
        assertThat(bucket.tryAcquire(1)).isFalse();
        assertThat(bucket.retryAfterMillis(1)).isGreaterThan(0);
    }

    @Test
    void refillsOverTime() throws InterruptedException {
        TokenBucket bucket = new TokenBucket(2, 1000);
        assertThat(bucket.tryAcquire(2)).isTrue();
        assertThat(bucket.tryAcquire(1)).isFalse();
        Thread.sleep(10);
        assertThat(bucket.tryAcquire(1)).isTrue();
    }

    @Test
    void registryEvictsWithoutLosingRecentKeys() {
        TokenBucketRegistry registry = new TokenBucketRegistry(1, 0.01, 2);
        assertThat(registry.tryAcquire("a", 1)).isTrue();
        assertThat(registry.tryAcquire("b", 1)).isTrue();
        assertThat(registry.tryAcquire("a", 1)).isFalse();
    }
}
