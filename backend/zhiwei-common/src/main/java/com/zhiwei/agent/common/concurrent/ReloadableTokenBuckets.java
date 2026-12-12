package com.zhiwei.agent.common.concurrent;

import com.zhiwei.agent.common.config.RateLimitProperties;

/**
 * 参数可以变化的进程内令牌桶集合：Redis 不可用时的兜底限流用。
 * <p>
 * 限流阈值支持在配置中心热更新，Redis 路径每次请求都会带上最新参数；进程内的 {@link TokenBucketRegistry}
 * 参数在构造时固定，所以这里在参数变化时换一个新的 registry（旧桶里的计数随之丢弃，限流会短暂放宽一次，可以接受）。
 */
public final class ReloadableTokenBuckets {

    private final int maxEntries;
    private volatile Snapshot current;

    private record Snapshot(double capacity, double refillPerSecond, TokenBucketRegistry registry) {
    }

    /**
     * @param maxEntries 最多保留的桶数量，超过后由 {@link TokenBucketRegistry} 清理
     */
    public ReloadableTokenBuckets(int maxEntries) {
        this.maxEntries = maxEntries;
    }

    /** 按当前参数取 registry；参数与上次不同时新建一个。 */
    public TokenBucketRegistry registry(RateLimitProperties.Bucket bucket) {
        Snapshot snapshot = current;
        if (snapshot != null && snapshot.capacity() == bucket.getCapacity()
                && snapshot.refillPerSecond() == bucket.getRefillPerSecond()) {
            return snapshot.registry();
        }
        synchronized (this) {
            snapshot = current;
            if (snapshot == null || snapshot.capacity() != bucket.getCapacity()
                    || snapshot.refillPerSecond() != bucket.getRefillPerSecond()) {
                snapshot = new Snapshot(bucket.getCapacity(), bucket.getRefillPerSecond(),
                        new TokenBucketRegistry(bucket.getCapacity(), bucket.getRefillPerSecond(), maxEntries));
                current = snapshot;
            }
            return snapshot.registry();
        }
    }
}
