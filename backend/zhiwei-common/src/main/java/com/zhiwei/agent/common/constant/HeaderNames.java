package com.zhiwei.agent.common.constant;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * 网关与各服务之间约定的请求头。
 * 外部请求中的同名头会在网关被剥离，避免伪造身份。
 * <p>
 * 写入方：网关 AuthGlobalFilter（对外请求）、InternalFeignConfig（服务间调用）；
 * 读取方：UserContextInterceptor、InternalAuthFilter、RequestIdFilter。
 */
public final class HeaderNames {

    /** 当前用户 ID（雪花 ID 的十进制字符串），网关验签 JWT 后注入。 */
    public static final String USER_ID = "X-User-Id";
    /** 当前用户所属租户 ID，网关取自 JWT 的 tid；服务间调用、线程池、MQ 消息都要透传。 */
    public static final String TENANT_ID = "X-Tenant-Id";
    /** 当前用户账号类型，取值 USER / ADMIN（粗粒度，细粒度权限见授权快照）。 */
    public static final String USER_ROLE = "X-User-Role";
    /** 当前用户展示名（优先昵称），经 {@link #encode(String)} URL 编码。 */
    public static final String USER_NAME = "X-User-Name";
    /** 服务间调用的共享密钥，/internal/** 接口据此鉴权；网关会剥离外部请求携带的该头。 */
    public static final String INTERNAL_TOKEN = "X-Internal-Token";
    /** 请求标识，贯穿网关、Java 服务、ai-service 的日志与响应体。 */
    public static final String REQUEST_ID = "X-Request-Id";
    /** 代理链上的客户端 IP 列表，第一个为真实客户端 IP。 */
    public static final String FORWARDED_FOR = "X-Forwarded-For";

    private HeaderNames() {
    }

    /**
     * HTTP 头只保证 ISO-8859-1，中文昵称直接写入会变成 "????"。
     * 写入前统一 URL 编码，读取时解码。
     *
     * @return 编码后的值；value 为 null 时返回空串
     */
    public static String encode(String value) {
        return value == null ? "" : URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /**
     * 解码 {@link #encode(String)} 写入的值。
     *
     * @return 解码结果；null 或空串原样返回；不是合法 URL 编码（例如上游未编码直接传了明文）时返回原值，不抛异常
     */
    public static String decode(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }
}
