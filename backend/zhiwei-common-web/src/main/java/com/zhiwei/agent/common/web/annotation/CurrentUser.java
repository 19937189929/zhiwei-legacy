package com.zhiwei.agent.common.web.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 注入当前登录用户，等价于 {@code UserContext.require()}，但由 Spring 完成参数绑定。
 * 只用于必须登录的接口。
 * <p>
 * 参数类型必须是 LoginUser；解析逻辑见 {@link com.zhiwei.agent.common.web.resolver.CurrentUserArgumentResolver}。
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface CurrentUser {
}
