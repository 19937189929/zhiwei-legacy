package com.zhiwei.agent.common.redis.bloom;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class RedisBloomFilterTest {

    @Test
    void optimalParametersMatchTheStandardFormula() {
        // n = 100 万、p = 1%：m ≈ 958 万位（约 1.2MB），k = 7
        long m = RedisBloomFilter.optimalBits(1_000_000, 0.01);
        assertThat(m).isBetween(9_500_000L, 9_700_000L);
        assertThat(RedisBloomFilter.optimalHashes(1_000_000, m)).isEqualTo(7);
    }

    @Test
    @SuppressWarnings("unchecked")
    void addReportsMissingBitmapSoTheCallerCanRebuild() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        RedisBloomFilter filter = new RedisBloomFilter(redis, "t", 1000, 0.01);
        // 脚本返回 0：位图不存在，只记进了最近登记集合；不能在这里新建只含一个元素的位图
        org.mockito.Mockito.when(redis.execute(org.mockito.ArgumentMatchers.any(org.springframework.data.redis.core.script.RedisScript.class),
                org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any(Object[].class))).thenReturn(0L, 1L);
        assertThat(filter.add("1")).isFalse();
        assertThat(filter.add("1")).isTrue();
    }

    @Test
    void positionsAreDeterministicAndInRange() {
        RedisBloomFilter filter = new RedisBloomFilter(mock(StringRedisTemplate.class), "t", 1000, 0.01);
        long[] first = filter.positions("2128162125398257666");
        long[] second = filter.positions("2128162125398257666");
        assertThat(first).containsExactly(second).hasSize(filter.hashCount());
        for (long p : first) {
            assertThat(p).isBetween(0L, filter.bitSize() - 1);
        }
        assertThat(filter.positions("another-id")).isNotEqualTo(first);
    }
}
