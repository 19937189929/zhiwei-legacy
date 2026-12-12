package com.zhiwei.agent.common.web.filter;

import com.zhiwei.agent.common.constant.HeaderNames;
import com.zhiwei.agent.common.util.TraceIds;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * 请求标识过滤器。
 * <p>
 * 网关通常已经生成 X-Request-Id；服务被直接调用（例如内部接口、Swagger 调试）时这里兜底生成。
 * requestId 会进入 MDC，日志、响应体、Feign/Python 下游请求都带同一个值。
 */
public class RequestIdFilter extends OncePerRequestFilter {

    /** 写入 MDC 的键名，logback 模板和 TraceIdConverter 用同一个键读取。 */
    private static final String MDC_KEY = TraceIds.REQUEST_ID;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String requestId = request.getHeader(HeaderNames.REQUEST_ID);
        // 取 UUID 去掉横线后的前 16 位十六进制（64 位随机），足够在日志里区分请求，又比完整 UUID 短
        if (requestId == null || requestId.isBlank()) {
            requestId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }
        MDC.put(MDC_KEY, requestId);
        response.setHeader(HeaderNames.REQUEST_ID, requestId);
        // MDC 基于 ThreadLocal，Tomcat 线程会复用，必须在 finally 中清理，否则下一个请求会带上旧的 requestId
        try {
            filterChain.doFilter(request, response);
        } finally {
            MDC.remove(MDC_KEY);
        }
    }
}
