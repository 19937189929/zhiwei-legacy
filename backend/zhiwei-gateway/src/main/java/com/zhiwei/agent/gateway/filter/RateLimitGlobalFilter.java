package com.zhiwei.agent.gateway.filter;

import com.zhiwei.agent.common.concurrent.ReloadableTokenBuckets;
import com.zhiwei.agent.common.concurrent.TokenBucketRegistry;
import com.zhiwei.agent.common.config.RateLimitProperties;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.gateway.support.GatewayResponses;
import com.zhiwei.agent.gateway.support.ReactiveRateLimiter;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * 入口限流，按客户端 IP 维度的令牌桶。
 * <p>
 * 两级策略（阈值在配置中心 agent.rate-limit.gateway-ip / gateway-chat，支持热更新，默认值如下）：
 * - 普通接口：每 IP 120 容量、20/s 补充，挡住脚本刷接口；
 * - 对话流式接口：每 IP 6 容量、0.2/s 补充（约 5 秒回一个令牌，桶满后可连发 6 次），
 *   避免单个客户端并发占用大量模型配额。
 * <p>
 * 令牌桶放在 Redis，由所有网关副本共享（见 {@link ReactiveRateLimiter}）；
 * Redis 不可用时退回进程内桶，保证限流不会因为依赖故障变成"完全不限"。
 * 用户级的 Token 月度配额由 zhiwei-user 的 QuotaService 控制，与这里的请求频率限流互补。
 * <p>
 * 被限流时返回 429（{@link ErrorCode#RATE_LIMITED}），并设置 Retry-After 响应头（秒）。
 */
@Component
public class RateLimitGlobalFilter implements GlobalFilter, Ordered {

    /** Redis 不可用时的进程内兜底：普通接口与对话接口各一组，最多跟踪 20000 个 IP；阈值变化时自动换新。 */
    private final ReloadableTokenBuckets normalBuckets = new ReloadableTokenBuckets(20_000);
    private final ReloadableTokenBuckets chatBuckets = new ReloadableTokenBuckets(20_000);
    private final GatewayResponses responses;
    private final ReactiveRateLimiter redisLimiter;
    private final RateLimitProperties limits;

    public RateLimitGlobalFilter(GatewayResponses responses, ReactiveRateLimiter redisLimiter,
                                 RateLimitProperties limits) {
        this.responses = responses;
        this.redisLimiter = redisLimiter;
        this.limits = limits;
    }

    /**
     * 只对 /api/** 限流；actuator 等运维路径不计入，避免健康检查被误伤。
     */
    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String path = exchange.getRequest().getURI().getPath();
        if (!path.startsWith("/api/")) {
            return chain.filter(exchange);
        }
        String ip = resolveClientIp(exchange);
        boolean chat = path.startsWith("/api/chat/stream");
        // 每次请求读当前阈值：配置中心改完即生效
        RateLimitProperties.Bucket bucket = chat ? limits.getGatewayChat() : limits.getGatewayIp();

        return redisLimiter.tryAcquire(chat ? "gw-chat" : "gw", ip, bucket.getCapacity(), bucket.getRefillPerSecond())
                // Redis 不可用：退回进程内桶，按同样的容量与速率判断
                .switchIfEmpty(Mono.fromSupplier(() -> localDecision(ip, chat, bucket)))
                .flatMap(decision -> {
                    if (decision.allowed()) {
                        return chain.filter(exchange);
                    }
                    long retryAfter = Math.max(1, decision.waitMillis() / 1000);
                    exchange.getResponse().getHeaders().set("Retry-After", String.valueOf(retryAfter));
                    return responses.error(exchange.getResponse(), ErrorCode.RATE_LIMITED,
                            "请求过于频繁，请 " + retryAfter + " 秒后重试");
                });
    }

    /**
     * 进程内兜底的限流判定。
     * 多个副本各自计数，精度不如 Redis，但能保证"依赖故障时仍然限流"。
     */
    private ReactiveRateLimiter.Decision localDecision(String ip, boolean chat, RateLimitProperties.Bucket bucket) {
        TokenBucketRegistry registry = (chat ? chatBuckets : normalBuckets).registry(bucket);
        if (registry.tryAcquire(ip, 1)) {
            return new ReactiveRateLimiter.Decision(true, 0);
        }
        return new ReactiveRateLimiter.Decision(false, Math.max(1000, registry.retryAfterMillis(ip, 1)));
    }

    /**
     * 解析客户端 IP，优先级 X-Forwarded-For 第一段 → X-Real-IP → TCP 对端地址。
     * <p>
     * 前提是最外层 Nginx 会覆盖这两个头；若网关直接暴露公网，客户端可伪造 X-Forwarded-For 绕过限流。
     */
    private String resolveClientIp(ServerWebExchange exchange) {
        String forwarded = exchange.getRequest().getHeaders().getFirst("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            // 多级代理时格式为 "client, proxy1, proxy2"，第一段才是原始客户端
            return forwarded.split(",")[0].trim();
        }
        String realIp = exchange.getRequest().getHeaders().getFirst("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp;
        }
        var remote = exchange.getRequest().getRemoteAddress();
        return remote == null ? "unknown" : remote.getAddress().getHostAddress();
    }

    /** 在 RequestId 之后、鉴权之前执行：先挡流量再验签。 */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 10;
    }
}
