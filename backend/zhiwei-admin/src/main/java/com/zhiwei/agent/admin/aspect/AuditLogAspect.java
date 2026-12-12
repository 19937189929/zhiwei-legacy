package com.zhiwei.agent.admin.aspect;

import com.zhiwei.agent.admin.annotation.AuditLog;
import com.zhiwei.agent.admin.service.OperationLogService;
import com.zhiwei.agent.common.context.UserContext;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.common.util.Texts;
import com.zhiwei.agent.common.web.audit.AuditParams;
import jakarta.servlet.http.HttpServletRequest;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.ObjectMapper;


/**
 * 审计切面。
 * <p>
 * 记录动作与调用参数（截断到 1000 字），不记录响应体，避免把用户数据写进日志。
 * 审计失败不能影响业务，全部包裹 try/catch。
 */
@Aspect
@Component
public class AuditLogAspect {

    private static final Logger log = LoggerFactory.getLogger(AuditLogAspect.class);

    private final OperationLogService operationLogService;
    private final ObjectMapper objectMapper;

    public AuditLogAspect(OperationLogService operationLogService, ObjectMapper objectMapper) {
        this.operationLogService = operationLogService;
        this.objectMapper = objectMapper;
    }

    /**
     * 拦截所有标注了 @AuditLog 的方法。"@annotation(auditLog)" 中的 auditLog 与参数名对应，
     * Spring 会把方法上的注解实例直接注入进来，省去反射读取。
     * <p>
     * 先执行业务方法，成功后才记录：业务抛异常时 proceed 直接把异常抛出去，不会走到记录逻辑，
     * 所以审计表里只有成功的操作。
     */
    @Around("@annotation(auditLog)")
    public Object record(ProceedingJoinPoint joinPoint, AuditLog auditLog) throws Throwable {
        Object result = joinPoint.proceed();
        try {
            LoginUser operator = UserContext.get();
            HttpServletRequest request = currentRequest();
            operationLogService.record(
                    operator == null ? null : operator.id(),
                    operator == null ? "system" : (operator.nickname() == null ? operator.username() : operator.nickname()),
                    auditLog.value(),
                    request == null ? "" : request.getRequestURI(),
                    // 参数以 JSON 记录、API 密钥等敏感字段打码；不能用 Arrays.toString，record 的 toString 会带出明文密钥
                    Texts.truncate(AuditParams.describe(((MethodSignature) joinPoint.getSignature()).getParameterNames(),
                            joinPoint.getArgs(), objectMapper), 1000),
                    clientIp(request));
        } catch (Exception e) {
            log.warn("write audit log failed", e);
        }
        return result;
    }

    /** 从 RequestContextHolder 取当前请求；不在 HTTP 请求线程里（如 MQ 消费、定时任务）时返回 null。 */
    private HttpServletRequest currentRequest() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            return attributes.getRequest();
        }
        return null;
    }

    /**
     * 客户端 IP。经过 Nginx 和网关后 getRemoteAddr 拿到的是网关地址，所以优先取 X-Forwarded-For 的第一个值（最初的客户端）。
     * 这个头可以被客户端伪造，只适合审计参考，不能用于安全判断。
     */
    private String clientIp(HttpServletRequest request) {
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
