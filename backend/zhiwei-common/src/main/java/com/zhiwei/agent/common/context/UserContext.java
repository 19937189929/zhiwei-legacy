package com.zhiwei.agent.common.context;

import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.common.jwt.LoginUser;

/**
 * 当前请求用户。由 MVC 拦截器从网关注入的可信请求头还原，
 * 业务代码直接读取，不再层层传 userId。
 * <p>
 * 注意：异步线程不会自动继承 ThreadLocal，跨线程时必须显式捕获并传递，
 * 否则会出现"异步任务里拿不到用户"。common 中的 MdcTaskDecorator 已处理常见场景。
 * <p>
 * 生命周期：UserContextInterceptor.preHandle 写入，afterCompletion 清除；
 * Tomcat 线程会被复用，漏清会让下一个请求读到上一个用户。
 */
public final class UserContext {

    /** 当前线程的登录用户，未登录或非 HTTP 线程为 null。 */
    private static final ThreadLocal<LoginUser> HOLDER = new ThreadLocal<>();

    private UserContext() {
    }

    /** 绑定当前线程的用户，只应由拦截器或线程池装饰器调用。 */
    public static void set(LoginUser user) {
        HOLDER.set(user);
    }

    /**
     * 读取当前用户，允许未登录。
     *
     * @return 当前用户；未登录返回 null
     */
    public static LoginUser get() {
        return HOLDER.get();
    }

    /**
     * 读取当前用户，要求已登录。
     *
     * @return 当前用户，不为 null
     * @throws BizException {@link ErrorCode#UNAUTHORIZED}（HTTP 401）未登录时
     */
    public static LoginUser require() {
        LoginUser user = HOLDER.get();
        if (user == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        return user;
    }

    /**
     * 当前用户 ID，要求已登录。
     *
     * @throws BizException 未登录时抛 401
     */
    public static Long requireUserId() {
        return require().id();
    }

    /** 当前用户是否为管理员；未登录返回 false。 */
    public static boolean isAdmin() {
        LoginUser user = HOLDER.get();
        return user != null && user.isAdmin();
    }

    /** 清除当前线程的用户。用 remove 而不是 set(null)，避免 ThreadLocalMap 中残留条目。 */
    public static void clear() {
        HOLDER.remove();
    }
}
