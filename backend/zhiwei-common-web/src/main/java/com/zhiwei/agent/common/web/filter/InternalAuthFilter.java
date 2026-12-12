package com.zhiwei.agent.common.web.filter;

import tools.jackson.databind.ObjectMapper;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.config.InternalProperties;
import com.zhiwei.agent.common.constant.HeaderNames;
import com.zhiwei.agent.common.exception.ErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * /internal/** 接口的网关外保护。
 * <p>
 * 网关不会把外部请求转发到 /internal，但服务端口仍可能在内网暴露。
 * 这里再做一道服务端校验，密钥比较使用常量时间算法，避免时序侧信道。
 */
public class InternalAuthFilter extends OncePerRequestFilter {

    private final InternalProperties properties;
    private final ObjectMapper objectMapper;

    public InternalAuthFilter(InternalProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    /**
     * 以下情况跳过校验：关闭了内部鉴权（agent.internal.enabled=false，仅用于本地调试）、
     * 不是 /internal/ 路径、CORS 预检请求。
     * 注册时已经限定了 URL 模式，这里再判断一次路径，是为了防止有人改注册方式后漏掉保护。
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !properties.isEnabled()
                || !request.getRequestURI().startsWith("/internal/")
                || "OPTIONS".equalsIgnoreCase(request.getMethod());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String provided = request.getHeader(HeaderNames.INTERNAL_TOKEN);
        // 校验失败直接写出 JSON 响应并返回，不再调用 filterChain，请求到不了 Controller。
        // 过滤器里抛出的异常不会经过 @RestControllerAdvice，所以只能在这里手动输出统一格式
        if (!matches(properties.getToken(), provided)) {
            response.setStatus(ErrorCode.UNAUTHORIZED.httpStatus());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            objectMapper.writeValue(response.getWriter(),
                    ApiResult.fail(ErrorCode.UNAUTHORIZED.code(), "内部接口凭据无效"));
            return;
        }
        filterChain.doFilter(request, response);
    }

    /**
     * 常量时间比较：MessageDigest.isEqual 不会在第一个不同字节处提前返回，
     * 攻击者无法通过响应时间逐字节猜出令牌。
     */
    private boolean matches(String expected, String provided) {
        if (provided == null) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8));
    }
}
