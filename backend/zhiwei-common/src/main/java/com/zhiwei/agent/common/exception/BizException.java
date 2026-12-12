package com.zhiwei.agent.common.exception;

import lombok.Getter;

/**
 * 业务异常。只承载"能直接展示给用户"的信息，堆栈仅用于排查。
 * 不要用它包装参数校验以外的系统异常，否则会掩盖真实错误。
 * <p>
 * 由 GlobalExceptionHandler 统一转换为 {@code ApiResult.fail(code, message)}，HTTP 状态取 {@link ErrorCode#httpStatus()}。
 * Feign 调用失败时 Results 也会把上游错误码还原成本异常，使错误语义跨服务保持一致。
 */
@Getter
public class BizException extends RuntimeException {

    /** 错误码，决定响应体 code 与 HTTP 状态。 */
    private final ErrorCode errorCode;

    /** 使用错误码的默认文案。 */
    public BizException(ErrorCode errorCode) {
        super(errorCode.defaultMessage());
        this.errorCode = errorCode;
    }

    /** 使用自定义文案，文案会原样返回给前端。 */
    public BizException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    /** 携带原始异常，便于日志中保留根因；cause 不会暴露给前端。 */
    public BizException(ErrorCode errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
    }

    public static BizException of(ErrorCode errorCode) {
        return new BizException(errorCode);
    }

    public static BizException of(ErrorCode errorCode, String message) {
        return new BizException(errorCode, message);
    }

    /** 404：资源不存在或不属于当前用户（不区分两者，避免泄露他人资源是否存在）。 */
    public static BizException notFound(String message) {
        return new BizException(ErrorCode.NOT_FOUND, message);
    }

    /** 403：已登录但无权操作。 */
    public static BizException forbidden(String message) {
        return new BizException(ErrorCode.FORBIDDEN, message);
    }

    /** 400：请求参数或当前状态不允许该操作。 */
    public static BizException badRequest(String message) {
        return new BizException(ErrorCode.BAD_REQUEST, message);
    }
}
