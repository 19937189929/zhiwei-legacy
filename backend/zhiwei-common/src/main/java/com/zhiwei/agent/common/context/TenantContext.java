package com.zhiwei.agent.common.context;

import java.util.function.Supplier;

/**
 * 当前线程的租户。MyBatis-Plus 的租户拦截器据此给 SQL 追加 {@code tenant_id = ?}。
 * <p>
 * 约定：
 * <ul>
 *   <li><b>有租户</b>：来自用户请求的链路（网关 X-Tenant-Id → UserContextInterceptor），所有 SQL 自动限定在本租户；</li>
 *   <li><b>没有租户 = 系统上下文</b>：定时任务、MQ 消费者、启动任务、按主键的内部回调，不追加租户条件，
 *       写入带 tenant_id 的表时必须显式给实体赋值（表上没有默认值，漏赋值会直接报错而不是悄悄写进别的租户）；</li>
 *   <li><b>临时忽略</b>：{@link #ignore(Supplier)}，用于平台管理员跨租户统计、登录时按租户编码定位租户等少数场景。</li>
 * </ul>
 * 线程池通过 MdcTaskDecorator 透传，Feign 通过 InternalFeignConfig 透传，MQ 消息体自带 tenantId。
 */
public final class TenantContext {

    private static final ThreadLocal<Long> TENANT = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> IGNORE = new ThreadLocal<>();

    private TenantContext() {
    }

    public static void set(Long tenantId) {
        if (tenantId == null) {
            TENANT.remove();
        } else {
            TENANT.set(tenantId);
        }
    }

    /** 当前租户；系统上下文返回 null。 */
    public static Long get() {
        return TENANT.get();
    }

    /** 当前租户，要求存在（来自用户请求的链路）。 */
    public static Long require() {
        Long tenantId = TENANT.get();
        if (tenantId == null) {
            throw new IllegalStateException("当前线程没有租户上下文");
        }
        return tenantId;
    }

    /** 是否处于"临时忽略租户条件"的代码块内。 */
    public static boolean isIgnored() {
        return Boolean.TRUE.equals(IGNORE.get());
    }

    public static void clear() {
        TENANT.remove();
        IGNORE.remove();
    }

    /**
     * 以指定租户身份执行一段代码，结束后恢复原租户（可嵌套）。
     * MQ 消费者按消息里的 tenantId 写库、登录时定位到租户后查用户，都用这个方法。
     */
    public static <T> T callAs(Long tenantId, Supplier<T> action) {
        Long previous = TENANT.get();
        Boolean previousIgnore = IGNORE.get();
        set(tenantId);
        IGNORE.remove();
        try {
            return action.get();
        } finally {
            set(previous);
            restoreIgnore(previousIgnore);
        }
    }

    public static void runAs(Long tenantId, Runnable action) {
        callAs(tenantId, () -> {
            action.run();
            return null;
        });
    }

    /** 临时关闭租户条件（跨租户查询）。只应出现在平台级功能里，并且调用方自己负责权限判断。 */
    public static <T> T ignore(Supplier<T> action) {
        Boolean previous = IGNORE.get();
        IGNORE.set(Boolean.TRUE);
        try {
            return action.get();
        } finally {
            restoreIgnore(previous);
        }
    }

    public static void ignore(Runnable action) {
        ignore(() -> {
            action.run();
            return null;
        });
    }

    private static void restoreIgnore(Boolean previous) {
        if (previous == null) {
            IGNORE.remove();
        } else {
            IGNORE.set(previous);
        }
    }
}
