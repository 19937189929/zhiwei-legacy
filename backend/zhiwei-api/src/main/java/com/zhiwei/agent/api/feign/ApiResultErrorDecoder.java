package com.zhiwei.agent.api.feign;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import feign.Response;
import feign.codec.ErrorDecoder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * 把下游返回的非 2xx 响应还原成正确的异常类型。
 * <p>
 * 为什么需要它：Feign 默认对所有非 2xx 都抛 {@code FeignException}，
 * 这会把两类本质不同的失败混在一起：
 * <ul>
 *   <li><b>业务拒绝（4xx）</b>：下游正常工作，只是告诉你"存储空间不足""额度用完""资源不存在"。
 *       这类错误应该原样透传给前端（413 / 429 / 404），而且<b>不能计入熔断器的失败率</b>——
 *       否则一群额度用完的用户就能把账号服务"熔断"掉，所有人都无法提问；</li>
 *   <li><b>下游故障（5xx / 超时 / 连接失败）</b>：才是真正应该被熔断统计的失败。</li>
 * </ul>
 * 这里把 4xx 解析成 {@link BizException}（错误码与下游一致），5xx 交给默认解码器保持为 FeignException。
 * Resilience4j 配置中 {@code ignore-exceptions} 忽略 BizException，两者配合实现"只为故障熔断"。
 */
public class ApiResultErrorDecoder implements ErrorDecoder {

    private static final Logger log = LoggerFactory.getLogger(ApiResultErrorDecoder.class);

    private final ErrorDecoder fallback = new ErrorDecoder.Default();
    private final ObjectMapper objectMapper;

    public ApiResultErrorDecoder(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public Exception decode(String methodKey, Response response) {
        int status = response.status();
        if (status >= 400 && status < 500) {
            BizException business = parseBusinessError(response);
            if (business != null) {
                return business;
            }
        }
        return fallback.decode(methodKey, response);
    }

    /** 解析响应体中的 ApiResult；解析不出 code 时返回 null，交给默认解码器。 */
    private BizException parseBusinessError(Response response) {
        if (response.body() == null) {
            return null;
        }
        try (InputStream body = response.body().asInputStream()) {
            JsonNode root = objectMapper.readTree(new String(body.readAllBytes(), StandardCharsets.UTF_8));
            if (root == null || !root.has("code")) {
                return null;
            }
            int code = root.path("code").asInt();
            String message = root.path("message").asString("下游服务拒绝了请求");
            return new BizException(mapCode(code), message);
        } catch (Exception e) {
            log.debug("decode downstream error body failed", e);
            return null;
        }
    }

    /** 下游业务码映射回本地 ErrorCode，HTTP 状态随之保持一致；未知码归为 UPSTREAM_ERROR。 */
    static ErrorCode mapCode(int code) {
        for (ErrorCode candidate : ErrorCode.values()) {
            if (candidate.code() == code) {
                return candidate;
            }
        }
        return ErrorCode.UPSTREAM_ERROR;
    }
}
