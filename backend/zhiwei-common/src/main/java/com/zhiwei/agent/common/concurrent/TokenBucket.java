package com.zhiwei.agent.common.concurrent;

/**
 * 令牌桶限流器，单进程内使用。
 * <p>
 * 集群级限流用 Redis 令牌桶（{@code RedisRateLimiter}，Lua 原子扣减），这里是 Redis 不可用时的本地兜底，
 * 只承诺单实例语义：多副本时实际放行量是副本数倍。
 * <p>
 * 实现用 synchronized：临界区只有几次算术运算，竞争不激烈时比锁拆分更清晰；
 * 如果热点极高，可换成 StampedLock 或分段桶。
 * <p>
 * 采用惰性补充：不起定时线程，每次访问时按距上次补充经过的时间计算应补的令牌数。
 * 一般不直接 new，而是通过 {@link TokenBucketRegistry} 按 key 获取。
 */
public final class TokenBucket {

    /** 桶容量，即允许的最大突发请求数。 */
    private final double capacity;
    /** 每秒补充的令牌数，即长期平均允许的 QPS。 */
    private final double refillPerSecond;
    /** 当前剩余令牌数，可以是小数（按时间连续补充）。 */
    private double tokens;
    /** 上次补充的时刻，System.nanoTime() 读数；用单调时钟避免系统时间回拨导致令牌异常。 */
    private long lastRefillNanos;

    /**
     * 创建一个初始为满的令牌桶。
     *
     * @param capacity        桶容量，必须大于 0
     * @param refillPerSecond 每秒补充令牌数，必须大于 0
     * @throws IllegalArgumentException 参数不大于 0 时
     */
    public TokenBucket(double capacity, double refillPerSecond) {
        if (capacity <= 0 || refillPerSecond <= 0) {
            throw new IllegalArgumentException("capacity / refillPerSecond 必须大于 0");
        }
        this.capacity = capacity;
        this.refillPerSecond = refillPerSecond;
        this.tokens = capacity;
        this.lastRefillNanos = System.nanoTime();
    }

    /**
     * 尝试取走 permits 个令牌，不阻塞。
     *
     * @param permits 需要的令牌数，一般为 1
     * @return true 取到令牌、放行；false 令牌不足、应拒绝（令牌不会被部分扣减）
     */
    public synchronized boolean tryAcquire(int permits) {
        refill();
        if (tokens >= permits) {
            tokens -= permits;
            return true;
        }
        return false;
    }

    /** 下一次可用大约还要等多久，返回毫秒；已满则返回 0。用于填充 429 响应的 Retry-After。 */
    public synchronized long retryAfterMillis(int permits) {
        refill();
        if (tokens >= permits) {
            return 0;
        }
        double missing = permits - tokens;
        return (long) Math.ceil(missing / refillPerSecond * 1000);
    }

    /** 桶是否已满。满桶等价于"近期没有请求"，{@link TokenBucketRegistry} 据此判断可以回收。 */
    public synchronized boolean isFull() {
        refill();
        return tokens >= capacity;
    }

    /** 按经过的时间补充令牌，上限为 capacity。调用方必须已持有对象锁。 */
    private void refill() {
        long now = System.nanoTime();
        double elapsedSeconds = (now - lastRefillNanos) / 1_000_000_000.0;
        if (elapsedSeconds > 0) {
            tokens = Math.min(capacity, tokens + elapsedSeconds * refillPerSecond);
            lastRefillNanos = now;
        }
    }
}
