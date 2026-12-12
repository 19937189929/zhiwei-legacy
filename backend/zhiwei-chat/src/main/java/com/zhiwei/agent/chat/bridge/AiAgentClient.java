package com.zhiwei.agent.chat.bridge;

import com.zhiwei.agent.chat.dto.AgentStreamRequest;
import com.zhiwei.agent.common.config.InternalProperties;
import com.zhiwei.agent.common.constant.HeaderNames;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;

/**
 * Python Agent 服务的流式客户端。
 * <p>
 * 只做传输，不解析业务事件；解析与落库在 ChatService。这样 Agent 协议变化时改动集中在一处。
 * 超时策略交给上层 SseEmitter（5 分钟），这里不设置 per-request timeout，
 * 否则长回答会被 WebClient 提前掐断。
 * <p>
 * 寻址：base-url 默认 {@code http://zhiwei-ai}，配合 @LoadBalanced 的 Builder 走 Nacos 服务发现。
 * <p>
 * 熔断：整个 SSE Flux 包在名为 {@code ai-service} 的熔断器里。Python 连续失败（连接拒绝、5xx）时打开熔断，
 * 之后的提问在 {@link #isOpen()} 阶段就被拒绝——不再写消息、不再预占额度、不再占用 SSE 连接。
 * 流本身很长，所以该熔断器不统计慢调用（见 application.yml）。
 */
@Component
public class AiAgentClient {

    /** 指向 Python 服务的 WebClient，基础地址来自 agent.ai.base-url。 */
    private final WebClient webClient;
    /** 服务间共享令牌，Python 的 require_internal_token 依赖会校验。 */
    private final String internalToken;
    /** 到 AI 服务的熔断器。 */
    private final CircuitBreaker circuitBreaker;

    public AiAgentClient(WebClient.Builder builder,
                         @Value("${agent.ai.base-url:http://zhiwei-ai}") String baseUrl,
                         InternalProperties internalProperties,
                         CircuitBreakerRegistry circuitBreakerRegistry) {
        this.internalToken = internalProperties.getToken();
        this.webClient = builder
                .baseUrl(baseUrl)
                .build();
        this.circuitBreaker = circuitBreakerRegistry.circuitBreaker("ai-service");
    }

    /** 熔断器是否处于打开状态（快速失败）。半开时放行少量试探请求，返回 false。 */
    public boolean isOpen() {
        return circuitBreaker.getState() == CircuitBreaker.State.OPEN
                || circuitBreaker.getState() == CircuitBreaker.State.FORCED_OPEN;
    }

    /**
     * 调用 {@code POST /v1/agent/stream}，返回 Python 的 SSE 事件流。
     * 冷流：在 subscribe 之前不会真正发请求。
     *
     * @param requestId 当前链路 ID，透传给 Python 写日志
     * @return 每个元素是一帧 SSE，event 为事件名，data 为 JSON 字符串（保持原样，交给调用方解析）
     */
    public Flux<ServerSentEvent<String>> stream(AgentStreamRequest request, String requestId) {
        return webClient.post()
                .uri("/v1/agent/stream")
                .header(HeaderNames.INTERNAL_TOKEN, internalToken)
                .header(HeaderNames.REQUEST_ID, requestId == null ? "" : requestId)
                .header(HeaderNames.USER_ID, request.userId())
                .header(HeaderNames.TENANT_ID, request.tenantId() == null ? "" : request.tenantId())
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .bodyValue(request)
                .retrieve()
                // data 按字符串接收而不是反序列化成对象：不同事件的结构不同，由 ChatService 按事件名分别解析
                .bodyToFlux(new ParameterizedTypeReference<ServerSentEvent<String>>() {
                })
                // transformDeferred：每次订阅时才申请熔断许可；用户中途断开（取消订阅）不计为失败
                .transformDeferred(CircuitBreakerOperator.of(circuitBreaker));
    }
}
