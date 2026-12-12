package com.zhiwei.agent.user.audit;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标记需要审计的敏感操作。方法成功返回后，{@link AuditEventAspect} 经事务消息表发出操作审计事件，
 * 由运营服务写入 sys_operation_log；业务抛异常时不记录（审计表里只有真正生效的操作）。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface Audited {

    /** 动作名称，如"分配角色菜单"。 */
    String value();
}
