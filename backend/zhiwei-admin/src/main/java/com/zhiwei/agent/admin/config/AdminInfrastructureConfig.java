package com.zhiwei.agent.admin.config;

import com.zhiwei.agent.common.concurrent.ThreadPools;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.jvm.ExecutorServiceMetrics;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 运营后台的基础设施 Bean。
 */
@Configuration(proxyBeanMethods = false)
public class AdminInfrastructureConfig {

    /**
     * 看板聚合专用线程池：三个跨服务查询并行执行，任何一个慢不会拖住其他两个。
     * 线程数固定为 4，队列短，避免运营压力大时无限堆积。
     */
    @Bean(destroyMethod = "shutdown")
    public ThreadPoolExecutor dashboardExecutor(MeterRegistry meterRegistry) {
        ThreadPoolExecutor executor = ThreadPools.fixed("admin-dashboard", 6, 100);
        ExecutorServiceMetrics.monitor(meterRegistry, executor, "admin-dashboard");
        return executor;
    }

    /**
     * Agent 配置推送线程池：向 N 个 Python 实例并行推送 / 对账。
     * 4 线程足够覆盖常见的实例规模；队列满时由调用线程执行（CallerRunsPolicy），推送不会丢。
     */
    @Bean(destroyMethod = "shutdown")
    public ThreadPoolExecutor agentPushExecutor(MeterRegistry meterRegistry) {
        ThreadPoolExecutor executor = ThreadPools.fixed("agent-config-push", 4, 64);
        ExecutorServiceMetrics.monitor(meterRegistry, executor, "agent-config-push");
        return executor;
    }

    /**
     * 供 AgentConfigService 推送配置到 Python 使用。
     * 引入 webflux 只是为了用 WebClient，应用本身仍是 Spring MVC。
     * 这里定义之后，Spring Boot 自动配置的 WebClient.Builder 会因为 ConditionalOnMissingBean 让位，
     * 所以这个 Builder 不带 Boot 的默认定制（如全局 Jackson 编解码配置），对推送一个简单 JSON 没有影响。
     */
    @Bean
    public WebClient.Builder adminWebClientBuilder() {
        return WebClient.builder();
    }
}
