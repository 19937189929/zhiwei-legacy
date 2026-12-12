package com.zhiwei.agent.common.outbox;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zhiwei.agent.common.redis.lock.DistributedLock;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 中继：定期扫描本服务没有发出去的消息并重投。
 * <p>
 * 正常情况下消息在事务提交后几毫秒内就被发送线程投递掉，中继只处理异常情况：
 * MQ 宕机期间积压的消息、发送线程池满了被拒绝的、领取后实例崩溃的。
 * 多实例部署时用分布式锁保证同一服务同一时刻只有一个实例在扫描（领取本身的 CAS 已能防重，锁只是减少无效竞争）。
 */
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final int BATCH = 200;

    private final OutboxMessageMapper mapper;
    private final OutboxSender sender;
    private final DistributedLock lock;
    private final String producer;
    /** 最近一次扫描时的积压数（PENDING + 超时 SENDING），暴露为 outbox.backlog 指标。 */
    private final AtomicLong backlog = new AtomicLong();

    public OutboxRelay(OutboxMessageMapper mapper, OutboxSender sender, DistributedLock lock, String producer,
                       MeterRegistry meterRegistry) {
        this.mapper = mapper;
        this.sender = sender;
        this.lock = lock;
        this.producer = producer;
        Gauge.builder("outbox.backlog", backlog, AtomicLong::get).tag("producer", producer).register(meterRegistry);
    }

    @Scheduled(fixedDelayString = "${agent.outbox.relay-interval-ms:3000}", initialDelay = 5000)
    public void relay() {
        lock.tryLock("outbox-relay:" + producer, Duration.ofSeconds(30)).ifPresent(handle -> {
            try (handle) {
                relayOnce();
            } catch (Exception e) {
                log.warn("outbox relay round failed: {}", e.toString());
            }
        });
    }

    /** 扫描一批到期的消息并逐条投递，返回成功条数。 */
    int relayOnce() {
        LocalDateTime now = LocalDateTime.now();
        List<OutboxMessage> due = mapper.selectPage(new Page<>(1, BATCH, false), Wrappers.<OutboxMessage>lambdaQuery()
                        .select(OutboxMessage::getId)
                        .eq(OutboxMessage::getProducer, producer)
                        .and(w -> w.nested(p -> p.eq(OutboxMessage::getStatus, OutboxMessage.PENDING)
                                        .le(OutboxMessage::getNextRetryAt, now))
                                .or(p -> p.eq(OutboxMessage::getStatus, OutboxMessage.SENDING)
                                        .lt(OutboxMessage::getClaimedAt, now.minus(OutboxSender.STALE_CLAIM))))
                        .orderByAsc(OutboxMessage::getId))
                .getRecords();
        backlog.set(due.size());
        int ok = 0;
        for (OutboxMessage message : due) {
            if (sender.trySend(message.getId())) {
                ok++;
            }
        }
        if (!due.isEmpty()) {
            log.info("outbox relay: {} due, {} delivered", due.size(), ok);
        }
        return ok;
    }

    /** 每天清理 7 天前已送达的消息，表不会无限增长；FAILED 保留，等待人工排查。 */
    @Scheduled(cron = "0 41 3 * * *")
    public void cleanup() {
        lock.tryLock("outbox-cleanup:" + producer, Duration.ofMinutes(5)).ifPresent(handle -> {
            try (handle) {
                int removed = mapper.delete(Wrappers.<OutboxMessage>lambdaQuery()
                        .eq(OutboxMessage::getProducer, producer)
                        .eq(OutboxMessage::getStatus, OutboxMessage.SENT)
                        .lt(OutboxMessage::getSentAt, LocalDateTime.now().minusDays(7)));
                log.info("outbox cleanup removed {} sent messages", removed);
            }
        });
    }
}
