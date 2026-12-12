package com.zhiwei.agent.common.concurrent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 带业务前缀的线程工厂。线程名可读，线上 jstack / SkyWalking 线程面板能直接定位来源。
 * <p>
 * 由 {@link ThreadPools} 统一使用，线程名形如 {@code chat-finalize-1}、{@code knowledge-reindex-2}。
 */
public final class NamedThreadFactory implements ThreadFactory {

    private static final Logger log = LoggerFactory.getLogger(NamedThreadFactory.class);

    /** 线程名前缀，一般为业务线程池名称。 */
    private final String prefix;
    /** 线程序号，从 1 开始，每创建一个线程自增。 */
    private final AtomicInteger sequence = new AtomicInteger(1);
    /** 是否创建守护线程；守护线程不会阻止 JVM 退出。 */
    private final boolean daemon;

    /** 创建非守护线程的工厂。 */
    public NamedThreadFactory(String prefix) {
        this(prefix, false);
    }

    /**
     * @param prefix 线程名前缀
     * @param daemon true 创建守护线程
     */
    public NamedThreadFactory(String prefix, boolean daemon) {
        this.prefix = prefix;
        this.daemon = daemon;
    }

    @Override
    public Thread newThread(Runnable task) {
        Thread thread = new Thread(task, prefix + "-" + sequence.getAndIncrement());
        thread.setDaemon(daemon);
        // 只对 execute 提交的任务生效；submit 提交的异常被 Future 吞掉，不会走到这里
        thread.setUncaughtExceptionHandler((t, e) -> log.error("uncaught exception in thread {}", t.getName(), e));
        return thread;
    }
}
