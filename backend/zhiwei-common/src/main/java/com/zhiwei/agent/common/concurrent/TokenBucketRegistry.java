package com.zhiwei.agent.common.concurrent;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 按 key 维护的令牌桶集合。为防止恶意 IP 把内存打满，
 * 超过阈值时先清理已经回满的桶，仍然超限则整体清空（限流会短暂放宽，但不会 OOM）。
 * <p>
 * key 由调用方决定：网关用客户端 IP，对话服务用 userId，登录防爆破用小写用户名。所有桶共用同一组容量与补充速率参数。
 */
public final class TokenBucketRegistry {

    /** key 到令牌桶的映射，key 为 IP 或用户 ID 等限流维度。 */
    private final Map<String, TokenBucket> buckets = new ConcurrentHashMap<>();
    /**
     * 桶数量的近似计数。ConcurrentHashMap.size() 需要遍历计数单元，这里单独维护一个计数器让每次请求的判断更轻；
     * evict 与 computeIfAbsent 并发时可能与真实数量有少量偏差，只用于触发清理，不要求精确。
     */
    private final AtomicInteger size = new AtomicInteger();
    /** 每个桶的容量（允许的突发请求数）。 */
    private final double capacity;
    /** 每个桶每秒补充的令牌数。 */
    private final double refillPerSecond;
    /** 桶数量上限，超过后触发清理。 */
    private final int maxEntries;

    /**
     * @param capacity        每个桶的容量
     * @param refillPerSecond 每个桶每秒补充的令牌数
     * @param maxEntries      最多保留的桶数量
     */
    public TokenBucketRegistry(double capacity, double refillPerSecond, int maxEntries) {
        this.capacity = capacity;
        this.refillPerSecond = refillPerSecond;
        this.maxEntries = maxEntries;
    }

    /**
     * 对指定 key 尝试取令牌，key 首次出现时创建一个满桶。
     *
     * @param key     限流维度，如 IP、userId、用户名
     * @param permits 需要的令牌数
     * @return true 放行，false 应拒绝
     */
    public boolean tryAcquire(String key, int permits) {
        // computeIfAbsent 保证同一 key 只创建一个桶，计数器也只在真正创建时 +1
        TokenBucket bucket = buckets.computeIfAbsent(key, k -> {
            size.incrementAndGet();
            return new TokenBucket(capacity, refillPerSecond);
        });
        if (size.get() > maxEntries) {
            evict();
        }
        // 即使本桶在 evict 中被移除，这里仍使用已拿到的引用完成本次判断，下次请求会新建满桶
        return bucket.tryAcquire(permits);
    }

    /**
     * 查询 key 还需等待多久才能拿到令牌，用于 429 响应的 Retry-After。
     *
     * @return 毫秒数；key 没有对应的桶时返回 0
     */
    public long retryAfterMillis(String key, int permits) {
        TokenBucket bucket = buckets.get(key);
        return bucket == null ? 0 : bucket.retryAfterMillis(permits);
    }

    /**
     * 回收空闲桶。满桶说明该 key 近期没有请求，删掉后再来会重建满桶，对限流结果没有影响；
     * 若全是活跃桶仍超限，只能整体清空，以短暂放宽限流换取内存安全。
     */
    private void evict() {
        buckets.entrySet().removeIf(entry -> {
            if (entry.getValue().isFull()) {
                size.decrementAndGet();
                return true;
            }
            return false;
        });
        if (size.get() > maxEntries) {
            buckets.clear();
            size.set(0);
        }
    }
}
