package com.zhiwei.agent.chat.config;

import com.zhiwei.agent.common.concurrent.ThreadPools;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.jvm.ExecutorServiceMetrics;
import org.springframework.cloud.client.loadbalancer.LoadBalanced;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 对话服务的线程池与 WebClient。
 * 流式收尾（落库、扣额度）脱离 Reactor 线程执行，避免阻塞事件循环。
 */
@Configuration(proxyBeanMethods = false)
public class ChatInfrastructureConfig {

    /**
     * 调用 Python AI 服务的 WebClient.Builder。
     * <p>
     * {@code @LoadBalanced}：请求地址写服务名 {@code http://zhiwei-ai}，由 Spring Cloud LoadBalancer
     * 从 Nacos 取健康实例并轮询。Python 启动时向 Nacos 注册、每 5 秒心跳，实例宕机 15 秒后被剔除，
     * 扩容只需多起一个 Python 进程，Java 侧不用改任何配置——这就是用注册中心而不是写死 IP 的意义。
     */
    @Bean
    @LoadBalanced
    public WebClient.Builder webClientBuilder() {
        return WebClient.builder();
    }

    /**
     * 流式对话收尾线程池：4 线程、队列 500，满了由提交线程执行。
     * 收尾包含写库和 Feign 调用，都是阻塞操作，不能放在 Reactor 的事件循环线程里。
     */
    @Bean(destroyMethod = "shutdown")
    public ThreadPoolExecutor chatFinalizeExecutor(MeterRegistry meterRegistry) {
        ThreadPoolExecutor executor = ThreadPools.fixed("chat-finalize", 4, 500);
        // 线程池指标（活跃线程、队列长度、完成任务数）注册到 Micrometer，/actuator/metrics 可查，
        // 队列持续堆积说明收尾（写库、扣额度）成了瓶颈，需要扩线程或排查下游
        ExecutorServiceMetrics.monitor(meterRegistry, executor, "chat-finalize");
        return executor;
    }
}
