package com.zhiwei.agent.common.api;

import com.zhiwei.agent.common.util.TraceIds;
import org.slf4j.MDC;

/**
 * 统一响应体。
 * <p>
 * 约定 code=0 表示成功，非 0 由 {@link com.zhiwei.agent.common.exception.ErrorCode} 定义。
 * 前端只依赖 code 判断成败，HTTP 状态码仍保持语义（400/401/403/404/429/500），
 * 便于网关、Nginx、监控做状态码维度的统计。
 * <p>
 * 所有 Controller（对外 /api/** 与服务间 /internal/**）都返回它；Feign 客户端拿到后由
 * {@code com.zhiwei.agent.api.support.Results} 拆包并把非 0 code 还原为 BizException。
 *
 * @param code    业务码：0 成功；失败时取 {@link com.zhiwei.agent.common.exception.ErrorCode#code()}，如 40100、42901
 * @param message 提示文案：成功为 "ok"，失败为可直接展示给用户的中文说明
 * @param data    业务数据，失败或无返回值时为 null
 * @param traceId 当前请求的 requestId（取自 MDC），排查问题时让用户提供这个值即可在日志中定位；无请求上下文时为空串
 */
public record ApiResult<T>(int code, String message, T data, String traceId) {

    /** 成功并携带数据。 */
    public static <T> ApiResult<T> ok(T data) {
        return new ApiResult<>(0, "ok", data, currentTraceId());
    }

    /** 成功且无返回数据，用于写操作。 */
    public static ApiResult<Void> ok() {
        return new ApiResult<>(0, "ok", null, currentTraceId());
    }

    /**
     * 失败响应。一般不直接调用，而是抛 BizException 交给 GlobalExceptionHandler 统一生成。
     *
     * @param code    业务错误码
     * @param message 展示给用户的错误说明
     */
    public static <T> ApiResult<T> fail(int code, String message) {
        return new ApiResult<>(code, message, null, currentTraceId());
    }

    private static String currentTraceId() {
        // RequestIdFilter 在请求入口写入 MDC；MQ 消费线程等非 HTTP 场景可能没有，返回空串而不是 null
        String requestId = MDC.get(TraceIds.REQUEST_ID);
        return requestId == null ? "" : requestId;
    }
}
