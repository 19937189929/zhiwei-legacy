package com.zhiwei.agent.api.config;

import com.zhiwei.agent.common.concurrent.MdcTaskDecorator;
import com.zhiwei.agent.common.concurrent.NamedThreadFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JCircuitBreakerFactory;
import org.springframework.cloud.client.circuitbreaker.Customizer;
import org.springframework.context.annotation.Bean;

import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 让 Feign 熔断器的执行线程继承调用方的上下文。
 * <p>
 * 背景：开启 {@code spring.cloud.openfeign.circuitbreaker.enabled} 后，每个 Feign 调用都被 Resilience4j 包裹，
 * 为了实现超时（TimeLimiter），真正的 HTTP 调用被提交到熔断器自己的线程池里执行。
 * Feign 的 RequestInterceptor（{@code InternalFeignConfig} 里写 X-Tenant-Id / X-User-Id / X-Request-Id 的地方）
 * 运行在那个线程上，读不到调用方的 ThreadLocal——结果是下游收不到租户头，按"系统上下文"执行，
 * 运营看板的统计变成了全平台的数字。
 * <p>
 * 做法：给熔断器工厂换一个"提交时捕获、执行时还原"的线程池（复用 {@link MdcTaskDecorator}：MDC + 用户 + 租户）。
 * 捕获发生在 execute() 被调用的那一刻，也就是调用方线程上；执行结束后清理，线程复用不会串号。
 * 分组线程池（按 Feign 客户端分组时使用）同样替换。
 */
@AutoConfiguration
@ConditionalOnClass(Resilience4JCircuitBreakerFactory.class)
public class FeignContextPropagationConfiguration {

    @Bean
    public Customizer<Resilience4JCircuitBreakerFactory> contextPropagatingCircuitBreakerExecutor() {
        ExecutorService executor = new ContextPropagatingExecutor(new ThreadPoolExecutor(
                8, 128, 60, TimeUnit.SECONDS, new SynchronousQueue<>(),
                new NamedThreadFactory("feign-cb", true), new ThreadPoolExecutor.CallerRunsPolicy()));
        return factory -> {
            factory.configureExecutorService(executor);
            factory.configureGroupExecutorService(group -> executor);
        };
    }

    /**
     * 包装一个线程池：每个任务在提交线程上捕获上下文，在执行线程上还原。
     * 继承 AbstractExecutorService，submit / invokeAll 最终都会走到 {@link #execute}，只需要在这里装饰。
     */
    static final class ContextPropagatingExecutor extends AbstractExecutorService {

        private final ThreadPoolExecutor delegate;
        private final MdcTaskDecorator decorator = new MdcTaskDecorator();

        ContextPropagatingExecutor(ThreadPoolExecutor delegate) {
            this.delegate = delegate;
        }

        @Override
        public void execute(Runnable command) {
            delegate.execute(decorator.decorate(command));
        }

        @Override
        public void shutdown() {
            delegate.shutdown();
        }

        @Override
        public List<Runnable> shutdownNow() {
            return delegate.shutdownNow();
        }

        @Override
        public boolean isShutdown() {
            return delegate.isShutdown();
        }

        @Override
        public boolean isTerminated() {
            return delegate.isTerminated();
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
            return delegate.awaitTermination(timeout, unit);
        }
    }
}
