package com.zhiwei.agent.gateway.controller;

import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.exception.ErrorCode;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * 网关熔断降级出口。
 * <p>
 * 路由上的 CircuitBreaker 过滤器在以下情况把请求 forward 到这里：
 * 熔断器处于打开状态、调用超时、下游返回 5xx。
 * 返回与业务服务同一份 JSON 契约（code=50300），前端按普通错误提示"服务繁忙"，不会白屏或长时间转圈。
 * <p>
 * 为什么网关要熔断：下游实例卡死时，如果网关仍一直转发，Netty 连接与等待中的请求会越积越多，
 * 最终拖垮网关本身，所有服务一起不可用（雪崩）。快速失败把故障限制在单个服务内。
 * <p>
 * 日志里记下触发降级的真实原因（过滤器放在请求属性 CIRCUITBREAKER_EXECUTION_EXCEPTION_ATTR 里）：
 * 只写"触发了降级"时，压测里熔断器为什么打开根本查不出来——下游没有任何错误日志，异常发生在网关调用下游的那一跳。
 * 熔断器已打开时的直接拒绝（CallNotPermittedException）量很大，只记 DEBUG，避免刷屏。
 */
@RestController
@RequestMapping("/fallback")
public class FallbackController {

    private static final Logger log = LoggerFactory.getLogger(FallbackController.class);

    private static final Map<String, String> NAMES = Map.of(
            "zhiwei-user", "账号服务",
            "zhiwei-knowledge", "知识服务",
            "zhiwei-chat", "对话服务",
            "zhiwei-admin", "运营服务");

    @RequestMapping("/{service}")
    public Mono<ResponseEntity<ApiResult<Void>>> fallback(@PathVariable("service") String service,
                                                         ServerWebExchange exchange) {
        String name = NAMES.getOrDefault(service, service);
        Throwable cause = exchange.getAttribute(ServerWebExchangeUtils.CIRCUITBREAKER_EXECUTION_EXCEPTION_ATTR);
        if (cause instanceof CallNotPermittedException) {
            log.debug("circuit breaker open, rejected request to {}", service);
        } else {
            log.warn("gateway circuit breaker fallback for {}: {}", service, describe(cause));
        }
        return Mono.just(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(ApiResult.fail(ErrorCode.SERVICE_UNAVAILABLE.code(),
                        name + "繁忙或暂不可用，已触发熔断保护，请稍后重试")));
    }

    /** 异常链里最底层的原因："类名: 消息"，例如 PrematureCloseException、ConnectException、TimeoutException。 */
    static String describe(Throwable cause) {
        if (cause == null) {
            return "unknown";
        }
        Throwable root = cause;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String text = root.getClass().getSimpleName() + ": " + root.getMessage();
        return root == cause ? text : cause.getClass().getSimpleName() + " <- " + text;
    }
}
