package com.zhiwei.agent.chat.service;

import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 流式对话的并发舱壁（Bulkhead）。
 * <p>
 * 为什么需要：一次流式回答会占住一个 SSE 连接、一个到 Python 的 HTTP 连接和若干秒的模型调用，
 * 它是全系统最贵的请求。网关的令牌桶只限制"发起频率"，限制不了"同时在跑的数量"——
 * 慢回答堆积时，即使每秒只放进来 5 个，几分钟后也会有上千个流同时挂着，把 Tomcat、连接池和 Python 一起拖垮。
 * <p>
 * 两层限制，都在提问的最前面判断，失败时还没有写库、没有预占额度：
 * <ul>
 *   <li><b>实例级</b>：{@link Semaphore} 限制本实例同时进行的流数量（默认 200），超出返回 503；
 *       用 tryAcquire 不阻塞——让用户排队等待只会让连接继续堆积；</li>
 *   <li><b>用户级</b>：{@link ConcurrentHashMap} + {@link AtomicInteger} 记录每个用户进行中的流（默认 2 个），
 *       防止单个用户开很多标签页把实例的额度占满，超出返回 429。</li>
 * </ul>
 * 释放时机：ChatService 的 finish 用 CAS 保证只执行一次，舱壁在那里释放，所以不会重复释放导致许可"变多"。
 * 计数归零时从 Map 中移除，避免长期运行后 Map 里堆满不活跃用户。
 */
@Component
public class StreamBulkhead {

    private final Semaphore instancePermits;
    private final int maxPerUser;
    private final int maxConcurrent;
    private final ConcurrentHashMap<Long, AtomicInteger> perUser = new ConcurrentHashMap<>();

    public StreamBulkhead(@Value("${agent.chat.max-concurrent-streams:200}") int maxConcurrent,
                          @Value("${agent.chat.max-streams-per-user:2}") int maxPerUser,
                          MeterRegistry meterRegistry) {
        this.maxConcurrent = maxConcurrent;
        this.instancePermits = new Semaphore(maxConcurrent);
        this.maxPerUser = maxPerUser;
        // 暴露给 /actuator/metrics：chat.streams.active，压测时直接观察舱壁水位
        Gauge.builder("chat.streams.active", this, StreamBulkhead::activeStreams)
                .description("当前实例进行中的流式对话数")
                .register(meterRegistry);
    }

    /**
     * 申请一个流式对话名额。
     *
     * @throws BizException 503 实例已满；429 该用户进行中的回答过多
     */
    public void acquire(Long userId) {
        if (!instancePermits.tryAcquire()) {
            throw new BizException(ErrorCode.SERVICE_UNAVAILABLE, "当前提问人数较多，请稍后再试");
        }
        AtomicInteger counter = perUser.computeIfAbsent(userId, k -> new AtomicInteger());
        if (counter.incrementAndGet() > maxPerUser) {
            // 回滚两层计数，再拒绝
            decrement(userId);
            instancePermits.release();
            throw new BizException(ErrorCode.RATE_LIMITED,
                    "你已有 " + maxPerUser + " 个回答正在生成，请等待完成后再提问");
        }
    }

    /** 归还名额。只能在 finish 的 CAS 分支里调用一次。 */
    public void release(Long userId) {
        decrement(userId);
        instancePermits.release();
    }

    /** 当前实例进行中的流数量。 */
    public int activeStreams() {
        return maxConcurrent - instancePermits.availablePermits();
    }

    /**
     * 计数减一，归零时移除。用 computeIfPresent 保证"判断为 0"与"移除"是原子的：
     * 否则另一个线程可能在移除前刚把计数加到 1，移除后它的计数就丢了。
     */
    private void decrement(Long userId) {
        perUser.computeIfPresent(userId, (k, counter) -> counter.decrementAndGet() <= 0 ? null : counter);
    }
}
