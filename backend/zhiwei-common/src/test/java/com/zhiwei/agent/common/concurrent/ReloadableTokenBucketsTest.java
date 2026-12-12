package com.zhiwei.agent.common.concurrent;

import com.zhiwei.agent.common.config.RateLimitProperties;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReloadableTokenBucketsTest {

    @Test
    void reusesRegistryWhileThresholdUnchanged() {
        ReloadableTokenBuckets buckets = new ReloadableTokenBuckets(100);
        RateLimitProperties.Bucket bucket = new RateLimitProperties.Bucket(2, 0.001);

        TokenBucketRegistry first = buckets.registry(bucket);
        assertThat(first.tryAcquire("u", 1)).isTrue();
        assertThat(first.tryAcquire("u", 1)).isTrue();
        // 同一组参数拿到的是同一个 registry：计数延续，第三次被拒
        assertThat(buckets.registry(bucket)).isSameAs(first);
        assertThat(buckets.registry(bucket).tryAcquire("u", 1)).isFalse();
    }

    @Test
    void switchesToNewThresholdAfterConfigChange() {
        ReloadableTokenBuckets buckets = new ReloadableTokenBuckets(100);
        RateLimitProperties.Bucket bucket = new RateLimitProperties.Bucket(1, 0.001);
        TokenBucketRegistry before = buckets.registry(bucket);
        assertThat(before.tryAcquire("u", 1)).isTrue();
        assertThat(before.tryAcquire("u", 1)).isFalse();

        // 配置中心把容量调到 3：换新 registry，新阈值立即生效
        bucket.setCapacity(3);
        TokenBucketRegistry after = buckets.registry(bucket);
        assertThat(after).isNotSameAs(before);
        assertThat(after.tryAcquire("u", 1)).isTrue();
        assertThat(after.tryAcquire("u", 1)).isTrue();
        assertThat(after.tryAcquire("u", 1)).isTrue();
        assertThat(after.tryAcquire("u", 1)).isFalse();
    }

    @Test
    void defaultsMatchFormerHardCodedValues() {
        RateLimitProperties limits = new RateLimitProperties();
        assertThat(limits.getGatewayIp().getCapacity()).isEqualTo(120);
        assertThat(limits.getGatewayIp().getRefillPerSecond()).isEqualTo(20);
        assertThat(limits.getGatewayChat().getRefillPerSecond()).isEqualTo(0.2);
        assertThat(limits.getChatUser().getCapacity()).isEqualTo(6);
        assertThat(limits.getLogin().getCapacity()).isEqualTo(10);
    }

    @Test
    void rejectsNonPositiveThreshold() {
        RateLimitProperties.Bucket bucket = new RateLimitProperties.Bucket(1, 1);
        assertThatThrownBy(() -> bucket.setCapacity(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> bucket.setRefillPerSecond(-1)).isInstanceOf(IllegalArgumentException.class);
    }
}
