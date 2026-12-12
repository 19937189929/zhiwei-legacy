package com.zhiwei.agent.common.redis.limit;

import com.zhiwei.agent.common.redis.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scripting.support.ResourceScriptSource;

import java.util.List;
import java.util.Optional;

/**
 * 集群级令牌桶限流（Servlet 服务使用，网关有对应的响应式实现）。
 * <p>
 * 原来的 {@code TokenBucketRegistry} 是进程内的，部署 N 个实例时实际放行量是 N 倍。
 * 这里把桶放到 Redis，所有实例共享同一个桶；补充与扣减在 Lua 里原子完成，没有并发窗口。
 * <p>
 * Redis 不可用时返回 empty，由调用方退回进程内限流，保证限流组件故障不会把业务一起拖垮。
 */
public class RedisRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RedisRateLimiter.class);
    @SuppressWarnings("rawtypes")
    private final DefaultRedisScript<List> script;
    private final StringRedisTemplate redis;

    public RedisRateLimiter(StringRedisTemplate redis) {
        this.redis = redis;
        this.script = new DefaultRedisScript<>();
        this.script.setScriptSource(new ResourceScriptSource(new ClassPathResource("lua/token_bucket.lua")));
        this.script.setResultType(List.class);
    }

    /**
     * 尝试取一个令牌。
     *
     * @param scope           限流场景，如 chat、login
     * @param id              限流维度，如用户 ID、IP
     * @param capacity        桶容量（最大突发）
     * @param refillPerSecond 每秒补充数
     * @return 判定结果；Redis 不可用时为 empty
     */
    public Optional<Decision> tryAcquire(String scope, String id, double capacity, double refillPerSecond) {
        // 桶回满需要 capacity / rate 秒，TTL 取它的两倍，空闲桶自动清理
        long ttlSeconds = Math.max(60, (long) Math.ceil(capacity / refillPerSecond) * 2);
        try {
            List<?> result = redis.execute(script, List.of(RedisKeys.rateLimit(scope, id)),
                    String.valueOf(capacity), String.valueOf(refillPerSecond), "1", String.valueOf(ttlSeconds));
            if (result == null || result.size() < 2) {
                return Optional.empty();
            }
            boolean allowed = ((Number) result.get(0)).longValue() == 1;
            long waitMillis = ((Number) result.get(1)).longValue();
            return Optional.of(new Decision(allowed, waitMillis));
        } catch (Exception e) {
            log.warn("redis rate limiter unavailable, scope={}", scope, e);
            return Optional.empty();
        }
    }

    /**
     * 限流判定。
     *
     * @param allowed    是否放行
     * @param waitMillis 被拒绝时大约还要等多久
     */
    public record Decision(boolean allowed, long waitMillis) {
    }
}
