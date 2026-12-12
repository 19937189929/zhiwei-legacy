package com.zhiwei.agent.user.audit;

import tools.jackson.databind.ObjectMapper;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.context.UserContext;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.common.mq.MqConstants;
import com.zhiwei.agent.common.mq.OperationLogEvent;
import com.zhiwei.agent.common.outbox.OutboxPublisher;
import com.zhiwei.agent.common.util.Texts;
import com.zhiwei.agent.common.web.audit.AuditParams;
import jakarta.servlet.http.HttpServletRequest;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;


/**
 * 敏感操作审计：方法成功后发出 {@link OperationLogEvent}。
 * <p>
 * 排在权限切面之后执行（权限不足的请求不会产生审计记录）。参数以 JSON 记录，密码等敏感字段打码
 * （{@link AuditParams}），否则"重置密码""新增成员"会把明文密码写进审计日志。
 * 审计失败只记日志，不影响业务结果。
 */
@Aspect
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 200)
public class AuditEventAspect {

    private static final Logger log = LoggerFactory.getLogger(AuditEventAspect.class);

    private final OutboxPublisher outbox;
    private final ObjectMapper objectMapper;

    public AuditEventAspect(OutboxPublisher outbox, ObjectMapper objectMapper) {
        this.outbox = outbox;
        this.objectMapper = objectMapper;
    }

    @Around("@annotation(audited)")
    public Object record(ProceedingJoinPoint joinPoint, Audited audited) throws Throwable {
        Object result = joinPoint.proceed();
        try {
            LoginUser operator = UserContext.get();
            HttpServletRequest request = currentRequest();
            outbox.publish(MqConstants.EXCHANGE, MqConstants.RK_OPERATION_LOG, new OperationLogEvent(
                    TenantContext.get(),
                    operator == null ? null : operator.id(),
                    operator == null ? "system" : (operator.nickname() == null ? operator.username() : operator.nickname()),
                    audited.value(),
                    request == null ? "" : request.getMethod() + " " + request.getRequestURI(),
                    Texts.truncate(describe(joinPoint), 1000),
                    clientIp(request),
                    System.currentTimeMillis()));
        } catch (Exception e) {
            log.warn("publish audit event failed action={}", audited.value(), e);
        }
        return result;
    }

    /** 参数名 → 参数值的 JSON，敏感字段打码，规则见 {@link AuditParams}。 */
    String describe(ProceedingJoinPoint joinPoint) {
        return AuditParams.describe(((MethodSignature) joinPoint.getSignature()).getParameterNames(),
                joinPoint.getArgs(), objectMapper);
    }

    private static HttpServletRequest currentRequest() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            return attributes.getRequest();
        }
        return null;
    }

    private static String clientIp(HttpServletRequest request) {
        if (request == null) {
            return "";
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }
}
