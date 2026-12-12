package com.zhiwei.agent.common.log;

import ch.qos.logback.classic.pattern.ClassicConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;

import java.lang.reflect.Method;

/**
 * 日志中的 trace 标识。
 * <p>
 * 有 SkyWalking agent 时取真实 traceId；本地不挂 agent 时退回网关生成的 requestId。
 * 用反射而不是直接依赖 apm-toolkit：agent 是可选的，未挂载时不能因为 NoClassDefFoundError 让应用起不来。
 * <p>
 * 在 logback-spring.xml 中通过 conversionRule 注册为日志模式里的一个占位符。
 */
public class TraceIdConverter extends ClassicConverter {

    /** SkyWalking TraceContext.traceId() 静态方法；类不存在时为 null。类加载时只查找一次，避免每条日志都反射查找。 */
    private static final Method TRACE_CONTEXT_METHOD = lookupTraceContextMethod();

    private static Method lookupTraceContextMethod() {
        try {
            Class<?> clazz = Class.forName("org.apache.skywalking.apm.toolkit.trace.TraceContext");
            return clazz.getMethod("traceId");
        } catch (Throwable ignored) {
            // 捕获 Throwable 而不是 Exception：类缺失可能表现为 LinkageError
            return null;
        }
    }

    /**
     * @return SkyWalking traceId；拿不到时用 MDC 中的 requestId；两者都没有输出 "-"
     */
    @Override
    public String convert(ILoggingEvent event) {
        if (TRACE_CONTEXT_METHOD != null) {
            try {
                Object traceId = TRACE_CONTEXT_METHOD.invoke(null);
                if (traceId != null) {
                    String value = String.valueOf(traceId);
                    if (!value.isBlank()) {
                        return value;
                    }
                }
            } catch (Throwable ignored) {
                // agent 未就绪时忽略，继续使用 requestId
            }
        }
        // 读取的是日志事件快照里的 MDC，异步 appender 下也能拿到产生日志时的值
        String requestId = event.getMDCPropertyMap().get("requestId");
        return requestId == null || requestId.isBlank() ? "-" : requestId;
    }
}
