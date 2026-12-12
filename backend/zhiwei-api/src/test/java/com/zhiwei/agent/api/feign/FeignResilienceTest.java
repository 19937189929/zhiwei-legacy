package com.zhiwei.agent.api.feign;

import tools.jackson.databind.ObjectMapper;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import feign.FeignException;
import feign.Request;
import feign.Response;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FeignResilienceTest {

    private final ApiResultErrorDecoder decoder = new ApiResultErrorDecoder(new ObjectMapper());

    private Response response(int status, String body) {
        Request request = Request.create(Request.HttpMethod.GET, "http://zhiwei-user/x", Map.of(), null,
                StandardCharsets.UTF_8, null);
        return Response.builder().status(status).request(request).headers(Map.of())
                .body(body, StandardCharsets.UTF_8).build();
    }

    @Test
    void businessRejectionIsRestoredAsBizExceptionWithSameCode() {
        Exception e = decoder.decode("m", response(413, "{\"code\":41301,\"message\":\"存储空间不足\"}"));
        assertThat(e).isInstanceOf(BizException.class);
        assertThat(((BizException) e).getErrorCode()).isEqualTo(ErrorCode.STORAGE_EXCEEDED);
    }

    @Test
    void serverErrorStaysFeignExceptionSoCircuitBreakerCountsIt() {
        Exception e = decoder.decode("m", response(500, "{\"code\":50000,\"message\":\"boom\"}"));
        assertThat(e).isInstanceOf(FeignException.class);
    }

    @Test
    void fallbackRethrowsBusinessErrorsButDegradesFailures() {
        var factory = new DegradeFallbackFactory.UserFallback();
        UserInternalClient degraded = factory.create(new RuntimeException("connect refused"));
        ApiResult<?> result = degraded.stats();
        assertThat(result.code()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE.code());

        UserInternalClient business = factory.create(new BizException(ErrorCode.QUOTA_EXCEEDED, "额度用完"));
        assertThatThrownBy(business::stats).isInstanceOf(BizException.class);
    }
}
