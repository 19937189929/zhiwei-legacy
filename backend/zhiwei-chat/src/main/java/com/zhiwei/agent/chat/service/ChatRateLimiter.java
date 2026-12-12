package com.zhiwei.agent.chat.service;

import com.zhiwei.agent.common.concurrent.ReloadableTokenBuckets;
import com.zhiwei.agent.common.concurrent.TokenBucketRegistry;
import com.zhiwei.agent.common.config.RateLimitProperties;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.common.redis.limit.RedisRateLimiter;
import org.springframework.stereotype.Component;

/**
 * 按用户的提问限流：默认容量 6、每 10 秒补 1 个（配置中心 agent.rate-limit.chat-user，支持热更新）。
 * <p>
 * 优先用 Redis 的集群级令牌桶，多个对话服务实例共享同一份计数（进程内的桶在 3 个实例时会放行 3 倍请求）；
 * Redis 不可用时退回进程内令牌桶——限流组件故障不应该让用户完全无法提问，宁可暂时退化成单实例限流。
 */
@Component
public class ChatRateLimiter {

    private final RedisRateLimiter redisLimiter;
    private final RateLimitProperties limits;
    private final ReloadableTokenBuckets fallback = new ReloadableTokenBuckets(10_000);

    public ChatRateLimiter(RedisRateLimiter redisLimiter, RateLimitProperties limits) {
        this.redisLimiter = redisLimiter;
        this.limits = limits;
    }

    /** 超出频率时抛 429，提示还要等几秒。 */
    public void check(Long userId) {
        String key = String.valueOf(userId);
        RateLimitProperties.Bucket bucket = limits.getChatUser();
        var decision = redisLimiter.tryAcquire("chat", key, bucket.getCapacity(), bucket.getRefillPerSecond());
        if (decision.isPresent()) {
            if (!decision.get().allowed()) {
                throw rateLimited(decision.get().waitMillis());
            }
            return;
        }
        TokenBucketRegistry local = fallback.registry(bucket);
        if (!local.tryAcquire(key, 1)) {
            throw rateLimited(local.retryAfterMillis(key, 1));
        }
    }

    private static BizException rateLimited(long waitMillis) {
        long seconds = Math.max(1, waitMillis / 1000);
        return new BizException(ErrorCode.RATE_LIMITED, "提问过于频繁，请 " + seconds + " 秒后再试");
    }
}
