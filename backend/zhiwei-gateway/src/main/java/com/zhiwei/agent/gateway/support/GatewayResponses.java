package com.zhiwei.agent.gateway.support;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.exception.ErrorCode;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;

/**
 * 网关层错误输出。与 Servlet 服务保持同一份 JSON 契约（{@link ApiResult}），前端不需要为网关错误写特例。
 * <p>
 * 网关是 WebFlux，没有 common-web 的 GlobalExceptionHandler，鉴权与限流失败都通过这里直接写响应体。
 * 调用方：AuthGlobalFilter、RateLimitGlobalFilter。
 */
@Component
public class GatewayResponses {

    private final ObjectMapper objectMapper;

    public GatewayResponses(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 写出错误响应并结束请求。HTTP 状态码取自 {@link ErrorCode#httpStatus()}，响应体为 {code, message}。
     *
     * @param response 当前响应
     * @param code     业务错误码
     * @param message  给前端展示的提示语
     * @return 写出完成信号；调用方直接 return，不再调用 chain.filter
     */
    public Mono<Void> error(ServerHttpResponse response, ErrorCode code, String message) {
        response.setStatusCode(HttpStatus.valueOf(code.httpStatus()));
        response.getHeaders().setContentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8));
        byte[] body;
        try {
            body = objectMapper.writeValueAsBytes(ApiResult.fail(code.code(), message));
        } catch (JacksonException e) {
            // 序列化失败时手拼最小 JSON，保证前端仍能按 code 字段解析
            body = ("{\"code\":" + code.code() + ",\"message\":\"gateway error\"}").getBytes(StandardCharsets.UTF_8);
        }
        DataBuffer buffer = response.bufferFactory().wrap(body);
        return response.writeWith(Mono.just(buffer));
    }

    /** 使用错误码默认提示语的重载。 */
    public Mono<Void> error(ServerHttpResponse response, ErrorCode code) {
        return error(response, code, code.defaultMessage());
    }
}
