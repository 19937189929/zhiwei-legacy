package com.zhiwei.agent.common.concurrent;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ExpiringCacheTest {

    @Test
    void loadsOnceWithinTtl() {
        ExpiringCache<String, String> cache = new ExpiringCache<>(60_000, 10);
        String first = cache.getOrLoad("k", () -> "v1");
        String second = cache.getOrLoad("k", () -> "v2");
        assertThat(first).isEqualTo("v1");
        assertThat(second).isEqualTo("v1");
    }

    @Test
    void reloadsAfterExpiryAndInvalidate() throws InterruptedException {
        ExpiringCache<String, String> cache = new ExpiringCache<>(20, 10);
        assertThat(cache.getOrLoad("k", () -> "v1")).isEqualTo("v1");
        Thread.sleep(30);
        assertThat(cache.getOrLoad("k", () -> "v2")).isEqualTo("v2");

        cache.put("k", "v3");
        cache.invalidate("k");
        assertThat(cache.get("k")).isNull();
    }
}
