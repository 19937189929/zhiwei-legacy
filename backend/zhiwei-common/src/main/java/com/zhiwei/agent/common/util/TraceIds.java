package com.zhiwei.agent.common.util;

/**
 * MDC 键名。链路追踪要求 Java 日志、响应体、下游请求共享同一个请求标识。
 */
public final class TraceIds {

    /** 请求 ID，由网关生成并通过 X-Request-Id 头传递，各服务的 RequestIdFilter 放入 MDC。 */
    public static final String REQUEST_ID = "requestId";
    /** 链路 ID 的 MDC 键名。目前没有代码写入它：日志里的 trace 由 TraceIdConverter 直接从 SkyWalking 读取，读不到时用 requestId。 */
    public static final String TRACE_ID = "traceId";
    /** span ID 的 MDC 键名，目前同样没有代码写入，预留给接入完整链路追踪时使用。 */
    public static final String SPAN_ID = "spanId";

    private TraceIds() {
    }
}
