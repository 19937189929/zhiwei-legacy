package com.zhiwei.agent.common.concurrent;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 统一的线程池构造入口。
 * <p>
 * 三条约束：
 * 1. 有界队列 + CallerRunsPolicy，宁可让请求线程变慢，也不把内存堆爆；
 * 2. 线程数显式传入，禁止无界缓存线程池；
 * 3. 统一挂 MdcTaskDecorator，保证异步日志和用户上下文不丢。
 * <p>
 * 第 3 条依赖调用方：本方法返回的是原生 ThreadPoolExecutor，没有 TaskDecorator 挂点，
 * 需要传递上下文时由调用方在提交前用 {@link MdcTaskDecorator#decorate(Runnable)} 包装任务。
 */
public final class ThreadPools {

    private ThreadPools() {
    }

    /**
     * 创建固定大小、有界队列的线程池。
     *
     * @param name          线程名前缀，见 {@link NamedThreadFactory}
     * @param threads       核心线程数与最大线程数（两者相等，队列满后不会再扩线程）
     * @param queueCapacity 等待队列容量；队列满时由提交线程自己执行任务（CallerRunsPolicy），形成背压
     * @return 新建的线程池，调用方负责在应用关闭时 shutdown
     */
    public static ThreadPoolExecutor fixed(String name, int threads, int queueCapacity) {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                threads,
                threads,
                0L,
                TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(queueCapacity),
                new NamedThreadFactory(name),
                new ThreadPoolExecutor.CallerRunsPolicy());
        executor.allowCoreThreadTimeOut(false);
        return executor;
    }
}
