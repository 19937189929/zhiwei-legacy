package com.zhiwei.agent.common.outbox;

import com.zhiwei.agent.common.redis.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

/**
 * 消费端幂等（至少一次投递 + 去重 = 效果上恰好一次）。
 * <p>
 * 用 Redis SET NX 抢占事件 ID：抢到才处理，抢不到说明处理过（或正在被另一个消费者处理）。
 * 关键在失败路径：处理抛异常时<b>撤销标记</b>再把异常抛给容器，容器按配置退避重试，
 * 重试耗尽后转发到失败队列。如果标记留着，重投的消息会被当成"已处理"跳过，等于丢消息。
 * <p>
 * Redis 不可用时照常处理：宁可偶尔重复一次（通知多一条、审计多一行），也不要因为去重组件故障丢消息。
 * 需要严格恰好一次的场景（例如记账）不要只靠它，应在业务库里用唯一键去重。
 */
public final class ConsumerIdempotency {

    private static final Logger log = LoggerFactory.getLogger(ConsumerIdempotency.class);
    /** 去重标记的保留时间，远大于重试与中继补投的窗口。 */
    public static final Duration DEFAULT_TTL = Duration.ofDays(1);

    private ConsumerIdempotency() {
    }

    /**
     * @param consumer 消费者名，区分不同队列的去重空间
     * @param eventId  事件 ID（AMQP messageId 即事务消息表主键）；为空时不去重
     */
    public static void runOnce(StringRedisTemplate redis, String consumer, String eventId, Runnable action) {
        if (eventId == null || eventId.isBlank()) {
            action.run();
            return;
        }
        String key = RedisKeys.mqDedup(consumer, eventId);
        boolean marked;
        try {
            if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key, "1", DEFAULT_TTL))) {
                log.debug("duplicate message ignored consumer={} id={}", consumer, eventId);
                return;
            }
            marked = true;
        } catch (Exception e) {
            log.warn("dedup marker unavailable, processing anyway consumer={} id={}", consumer, eventId, e);
            marked = false;
        }
        try {
            action.run();
        } catch (RuntimeException e) {
            if (marked) {
                try {
                    redis.delete(key);
                } catch (Exception ignored) {
                    // 标记删不掉时最多 1 天后过期；这期间的重投会被跳过，失败本身已在日志与失败队列里
                }
            }
            throw e;
        }
    }
}
