package com.zhiwei.agent.gateway.filter;

import com.zhiwei.agent.common.constant.HeaderNames;
import com.zhiwei.agent.common.util.TraceIds;
import org.slf4j.MDC;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * 链路起点：为每个请求生成 requestId，写入响应头、下游请求头与 MDC。
 * 必须最先执行，保证后续过滤器（鉴权、限流）的错误响应也能带上同一个标识。
 * <p>
 * 下游 Servlet 服务由 common-web 的 RequestIdFilter 从 X-Request-Id 头读取同一个值放入 MDC，
 * Feign 调用和发往 Python 的请求再继续透传，一次请求在所有服务日志里可用同一个 ID 检索。
 */
@Component
public class RequestIdGlobalFilter implements GlobalFilter, Ordered {

    /** exchange attribute 键名，供网关内其他过滤器读取当前 requestId，不依赖 MDC。 */
    public static final String REQUEST_ID_ATTR = "zhiwei.requestId";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        // 沿用上游（Nginx / 前端）已有的 ID，便于把浏览器端日志和服务端日志对上
        String requestId = exchange.getRequest().getHeaders().getFirst(HeaderNames.REQUEST_ID);
        if (requestId == null || requestId.isBlank()) {
            requestId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }
        String finalRequestId = requestId;
        exchange.getResponse().getHeaders().set(HeaderNames.REQUEST_ID, finalRequestId);
        ServerHttpRequest mutated = exchange.getRequest().mutate()
                .headers(headers -> headers.set(HeaderNames.REQUEST_ID, finalRequestId))
                .build();
        exchange.getAttributes().put(REQUEST_ID_ATTR, finalRequestId);

        // MDC 基于 ThreadLocal，而 WebFlux 链路会切换线程，这里只能保证同步阶段的日志带上 requestId；
        // 需要可靠获取时应读 REQUEST_ID_ATTR
        MDC.put(TraceIds.REQUEST_ID, finalRequestId);
        return chain.filter(exchange.mutate().request(mutated).build())
                .doFinally(signal -> MDC.remove(TraceIds.REQUEST_ID));
    }

    /** 最高优先级，排在限流与鉴权之前。 */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
