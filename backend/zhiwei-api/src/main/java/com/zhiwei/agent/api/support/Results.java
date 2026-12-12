package com.zhiwei.agent.api.support;

import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import feign.FeignException;

import java.util.function.Supplier;

/**
 * 内部调用返回值处理。
 * <p>
 * Feign 对非 2xx 响应抛异常，对 2xx 但业务失败的响应则原样返回 ApiResult。
 * 两种形态在这里统一转成 BizException，业务代码无需关心传输层细节。
 */
public final class Results {

    private Results() {
    }

    /**
     * 执行一次 Feign 调用并拆出 data。
     * <p>
     * 下游返回业务失败时，按业务码映射回本地的 ErrorCode 重新抛出，HTTP 状态也随之保持一致
     * （例如账号服务返回 QUOTA_EXCEEDED，对话服务向前端返回的也是 429）。
     * 下游返回非 2xx、连接失败或超时时 Feign 抛 FeignException（超时是其子类 RetryableException），统一转成 UPSTREAM_ERROR。
     */
    public static <T> T call(Supplier<ApiResult<T>> supplier) {
        try {
            ApiResult<T> result = supplier.get();
            if (result == null) {
                throw new BizException(ErrorCode.UPSTREAM_ERROR, "上游服务返回空响应");
            }
            if (result.code() != 0) {
                throw new BizException(mapCode(result.code()), result.message());
            }
            return result.data();
        } catch (FeignException e) {
            throw new BizException(ErrorCode.UPSTREAM_ERROR,
                    "上游服务调用失败（" + e.status() + "）", e);
        }
    }

    /** 按业务码查找本地 ErrorCode，找不到时归为 UPSTREAM_ERROR。 */
    private static ErrorCode mapCode(int code) {
        for (ErrorCode candidate : ErrorCode.values()) {
            if (candidate.code() == code) {
                return candidate;
            }
        }
        return ErrorCode.UPSTREAM_ERROR;
    }
}
