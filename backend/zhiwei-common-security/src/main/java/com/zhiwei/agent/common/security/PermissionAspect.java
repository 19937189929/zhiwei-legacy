package com.zhiwei.agent.common.security;

import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.aop.support.AopUtils;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.Order;

import java.lang.reflect.Method;

/**
 * {@link RequirePermission} 的切面。方法上的注解优先于类上的注解。
 * 排在最前面执行：权限不足时不应进入事务、也不应写操作日志。
 */
@Aspect
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public class PermissionAspect {

    private final AuthorizationService authorizationService;

    public PermissionAspect(AuthorizationService authorizationService) {
        this.authorizationService = authorizationService;
    }

    @Around("@within(com.zhiwei.agent.common.security.RequirePermission)"
            + " || @annotation(com.zhiwei.agent.common.security.RequirePermission)")
    public Object check(ProceedingJoinPoint joinPoint) throws Throwable {
        Method method = ((MethodSignature) joinPoint.getSignature()).getMethod();
        RequirePermission annotation = AnnotatedElementUtils.findMergedAnnotation(method, RequirePermission.class);
        if (annotation == null) {
            annotation = AnnotatedElementUtils.findMergedAnnotation(
                    AopUtils.getTargetClass(joinPoint.getTarget()), RequirePermission.class);
        }
        if (annotation != null) {
            verify(authorizationService.current(), annotation);
        }
        return joinPoint.proceed();
    }

    /** 校验快照是否满足注解要求，不满足抛 403。 */
    static void verify(AuthorizationDto dto, RequirePermission annotation) {
        if (dto.superAdmin()) {
            return;
        }
        String[] required = annotation.value();
        if (annotation.logical() == RequirePermission.Logical.AND) {
            for (String permission : required) {
                if (!dto.has(permission)) {
                    throw new BizException(ErrorCode.FORBIDDEN, "缺少权限：" + permission);
                }
            }
            return;
        }
        for (String permission : required) {
            if (dto.has(permission)) {
                return;
            }
        }
        throw new BizException(ErrorCode.FORBIDDEN, "缺少权限：" + String.join(" / ", required));
    }
}
