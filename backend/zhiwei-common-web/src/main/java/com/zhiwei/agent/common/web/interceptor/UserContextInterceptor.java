package com.zhiwei.agent.common.web.interceptor;

import com.zhiwei.agent.common.constant.HeaderNames;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.context.UserContext;
import com.zhiwei.agent.common.enums.Role;
import com.zhiwei.agent.common.jwt.LoginUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.AsyncHandlerInterceptor;

/**
 * 从网关注入的可信请求头还原用户上下文。
 * <p>
 * 这里不做登录校验：网关已经验过 JWT 并剥离了外部伪造的同名头。
 * 服务只信任内网传来的 X-User-*，因此服务端口不应直接暴露到公网。
 * <p>
 * 网关只透传昵称（X-User-Name），没有单独透传登录名，所以这里的 LoginUser 中 username 和 nickname 是同一个值。
 * <p>
 * 清理时机有三处，覆盖同步和异步两种请求：
 * - 同步请求结束：afterCompletion；
 * - 异步请求（SSE）：Controller 返回 SseEmitter 后，原 Tomcat 线程上不会调用 afterCompletion，
 *   而是调用 afterConcurrentHandlingStarted，在这里清理原线程；异步结束后的再次分派会重新走 preHandle / afterCompletion；
 * - preHandle 开头先清一次，即使上面两处因异常被跳过，也不会把上一个请求的用户带进来。
 */
public class UserContextInterceptor implements AsyncHandlerInterceptor {

    /** 有 X-User-Id 时建立上下文，没有时保持为空；始终返回 true，是否必须登录由 @CurrentUser 或业务代码决定。 */
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        UserContext.clear();
        TenantContext.clear();
        Long tenantId = parseLong(request.getHeader(HeaderNames.TENANT_ID));
        // 租户头独立于用户头：Python 回调内部接口时可能只带租户
        TenantContext.set(tenantId);
        String userId = request.getHeader(HeaderNames.USER_ID);
        if (userId != null && !userId.isBlank()) {
            try {
                String name = HeaderNames.decode(request.getHeader(HeaderNames.USER_NAME));
                UserContext.set(new LoginUser(
                        Long.valueOf(userId),
                        tenantId,
                        name,
                        name,
                        Role.of(request.getHeader(HeaderNames.USER_ROLE))));
            } catch (NumberFormatException ignored) {
                // 请求头异常时不建立上下文，由业务侧按未登录处理
            }
        }
        return true;
    }

    /** 请求进入异步模式后，原线程马上会被 Tomcat 回收复用，在这里清理。 */
    @Override
    public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response,
                                               Object handler) {
        UserContext.clear();
        TenantContext.clear();
    }

    /** 请求结束后清理 ThreadLocal，防止线程复用时串号。 */
    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception ex) {
        UserContext.clear();
        TenantContext.clear();
    }

    private static Long parseLong(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
