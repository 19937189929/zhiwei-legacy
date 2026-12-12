package com.zhiwei.agent.common.security;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 功能权限校验。可以标在 Controller 类上（对所有方法生效）或方法上（优先于类上的注解）。
 * <pre>
 * &#64;RequirePermission("system:role:view")
 * &#64;RequirePermission(value = {"console:feedback:view", "console:document:view"}, logical = Logical.OR)
 * </pre>
 * 权限码与 sys_menu.perm 一一对应；平台超级管理员跳过校验。
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface RequirePermission {

    /** 权限码。 */
    String[] value();

    /** 多个权限码的组合方式，默认全部拥有。 */
    Logical logical() default Logical.AND;

    enum Logical {
        AND, OR
    }
}
