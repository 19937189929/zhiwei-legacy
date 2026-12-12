package com.zhiwei.agent.common.exception;

/**
 * 业务错误码。
 * <p>
 * 前三位与 HTTP 状态码对齐，后两位区分具体场景；HTTP 状态由 GlobalExceptionHandler 映射，
 * 不在 Controller 里手写 ResponseEntity。
 * <p>
 * 前端按 code 分支处理（如 40101 触发刷新令牌、42901 提示配额用完），新增错误码时需同步前端。
 */
public enum ErrorCode {

    /** 参数校验失败、请求体无法解析、业务前置条件不满足。 */
    BAD_REQUEST(40000, 400, "请求参数不合法"),
    /** 未携带令牌、令牌无效，或服务端拿不到用户上下文。 */
    UNAUTHORIZED(40100, 401, "未登录或登录已失效"),
    /** 访问令牌过期，前端应使用刷新令牌换取新令牌后重试。 */
    TOKEN_EXPIRED(40101, 401, "访问令牌已过期"),
    /** 刷新令牌不存在、已吊销或已过期，前端应跳转登录页。 */
    REFRESH_TOKEN_INVALID(40102, 401, "刷新令牌无效，请重新登录"),
    /** 访问令牌在签发后被主动吊销（改密、停用、角色变更），网关比对 Redis 中的吊销时间点后拒绝。 */
    TOKEN_REVOKED(40103, 401, "登录状态已失效，请重新登录"),
    /** 账号因连续输错密码被临时锁定。 */
    ACCOUNT_LOCKED(40301, 403, "账号已被临时锁定，请稍后再试"),
    /** 已登录但无权限，例如普通用户访问管理端接口。 */
    FORBIDDEN(40300, 403, "没有操作权限"),
    /** 租户被停用或已到期，该租户下所有账号不可登录、已签发的令牌立即失效。 */
    TENANT_DISABLED(40302, 403, "所在企业已停用或服务已到期，请联系管理员"),
    /** 资源不存在或不属于当前用户。 */
    NOT_FOUND(40400, 404, "资源不存在"),
    /** 资源当前状态不允许该操作，或唯一约束冲突（如用户名已存在）。 */
    CONFLICT(40900, 409, "资源状态冲突"),
    /** 本月 Token 配额不足，对话前置检查与结束扣减时抛出。 */
    QUOTA_EXCEEDED(42901, 429, "本月 Token 配额已用完"),
    /** 触发令牌桶限流（网关 IP 维度、对话用户维度、登录用户名维度）。 */
    RATE_LIMITED(42902, 429, "请求过于频繁，请稍后再试"),
    /** 上传文件超过 multipart 大小限制。 */
    PAYLOAD_TOO_LARGE(41300, 413, "文件超出大小限制"),
    /** 用户的文档存储空间不足（已用 + 本次上传 > 上限），上限由账号服务的 user_quota.storage_limit_bytes 决定。 */
    STORAGE_EXCEEDED(41301, 413, "存储空间不足"),
    /** 文件扩展名不在白名单（pdf / docx / md / txt），或 Content-Type 不受支持。 */
    UNSUPPORTED_FILE(41500, 415, "不支持的文件类型"),
    /** 未预期的异常，具体原因只写日志不返回前端。 */
    INTERNAL_ERROR(50000, 500, "服务内部错误"),
    /** 下游服务（其他微服务、ai-service、MQ）调用失败或返回了无法识别的错误码。 */
    UPSTREAM_ERROR(50200, 502, "依赖服务调用失败"),
    /** 服务暂时不可用，如网关找不到可用实例。 */
    SERVICE_UNAVAILABLE(50300, 503, "服务暂不可用");

    /** 响应体中的业务码，五位数字。 */
    private final int code;
    /** 对应的 HTTP 状态码。 */
    private final int httpStatus;
    /** 未指定文案时返回给前端的默认提示。 */
    private final String defaultMessage;

    ErrorCode(int code, int httpStatus, String defaultMessage) {
        this.code = code;
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }

    /** 业务码，写入 ApiResult.code。 */
    public int code() {
        return code;
    }

    /** HTTP 状态码。 */
    public int httpStatus() {
        return httpStatus;
    }

    /** 默认提示文案。 */
    public String defaultMessage() {
        return defaultMessage;
    }
}
