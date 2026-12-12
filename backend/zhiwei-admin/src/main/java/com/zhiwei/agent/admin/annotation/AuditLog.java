package com.zhiwei.agent.admin.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标记需要审计的管理端操作。只加在写接口上。
 * 由 AuditLogAspect 拦截，方法执行成功后写一条 sys_operation_log；方法抛异常时不记录。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface AuditLog {

    /** 操作名称，如"调整用户配额" */
    String value();
}
