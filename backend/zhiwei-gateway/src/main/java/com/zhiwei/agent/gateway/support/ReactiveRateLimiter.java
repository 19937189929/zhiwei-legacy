package com.zhiwei.agent.gateway.support;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scripting.support.ResourceScriptSource;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 网关的集群级令牌桶限流。
 * <p>
 * 原实现是进程内的 {@code TokenBucketRegistry}，网关多副本部署时每个副本各自计数，
 * 实际放行量会随副本数线性放大。这里把桶放到 Redis，所有副本共享同一份状态，
 * 判断与扣减在 Lua 里原子完成（见 {@code lua/gateway_rate_limit.lua}）。
 * <p>
 * 返回 empty 表示 Redis 不可用，调用方退回进程内限流：限流组件故障不能让网关直接放行所有流量，
 * 也不能把请求全部拒绝。
 */
@Component
public class ReactiveRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(ReactiveRateLimiter.class);

    /**
     * 桶 key 前缀。与 {@code com.zhiwei.agent.common.redis.RedisKeys.rateLimit} 保持一致；
     * 网关是 WebFlux，不依赖 common-redis（它基于阻塞的 StringRedisTemplate），
     * 所以这里直接写常量，由测试保证与账号服务侧的 key 规范一致。
     */
    private static final String RATE_LIMIT_PREFIX = "zw:rl:";

    @SuppressWarnings("rawtypes")
    private final DefaultRedisScript<Long> script;
    private final ReactiveStringRedisTemplate redis;

    public ReactiveRateLimiter(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
        this.script = new DefaultRedisScript<>();
        // 脚本返回 1/0，用 Long 接收最稳妥
        this.script.setScriptSource(new ResourceScriptSource(new ClassPathResource("lua/gateway_rate_limit.lua")));
        this.script.setResultType(Long.class);
    }

    /**
     * 尝试取一个令牌。
     *
     * @param scope           限流场景，chat 或 normal
     * @param id              维度，通常是客户端 IP
     * @param capacity        桶容量（最大突发）
     * @param refillPerSecond 每秒补充数
     * @return 判定结果；Redis 不可用时为 empty
     */
    public Mono<Decision> tryAcquire(String scope, String id, double capacity, double refillPerSecond) {
        // 桶从空到满需要 capacity / rate 秒，TTL 取两倍，空闲 IP 的桶自动消失
        long ttl = Math.max(60, (long) Math.ceil(capacity / refillPerSecond) * 2);
        return redis.execute(script, List.of(RATE_LIMIT_PREFIX + scope + ":" + id),
                        List.of(String.valueOf(capacity), String.valueOf(refillPerSecond), "1", String.valueOf(ttl)))
                .next()
                .map(value -> new Decision(value == 1L, value == 1L ? 0
                        : (long) Math.ceil(1000 / refillPerSecond)))
                .onErrorResume(e -> {
                    log.warn("gateway redis limiter unavailable, fallback to local bucket", e);
                    return Mono.empty();
                });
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
