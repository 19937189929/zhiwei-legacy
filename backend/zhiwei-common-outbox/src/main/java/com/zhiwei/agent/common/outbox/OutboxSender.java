package com.zhiwei.agent.common.outbox;

import tools.jackson.databind.ObjectMapper;
import com.zhiwei.agent.common.util.TraceIds;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;

/**
 * 投递一条 outbox 消息并等待 Broker 确认。
 * <p>
 * 只有拿到 publisher confirm 的 ack、且消息没有因为路由不到队列被退回（mandatory），才算成功。
 * {@code convertAndSend} 返回只代表"写进了本地 socket 缓冲区"，不代表 Broker 已经落盘——这是消息丢失的另一个常见原因。
 */
public class OutboxSender {

    private static final Logger log = LoggerFactory.getLogger(OutboxSender.class);
    /** 最多投递 10 次（含首次），之后进入 FAILED。 */
    static final int MAX_ATTEMPTS = 10;
    /** SENDING 超过这么久没有结果，认为领取它的线程 / 实例已经失联。 */
    static final Duration STALE_CLAIM = Duration.ofSeconds(60);
    private static final long CONFIRM_TIMEOUT_SECONDS = 5;

    private final OutboxMessageMapper mapper;
    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;
    private final Counter sent;
    private final Counter failed;

    public OutboxSender(OutboxMessageMapper mapper, RabbitTemplate rabbitTemplate, ObjectMapper objectMapper,
                        MeterRegistry meterRegistry) {
        this.mapper = mapper;
        this.rabbitTemplate = rabbitTemplate;
        this.objectMapper = objectMapper;
        this.sent = Counter.builder("outbox.sent").register(meterRegistry);
        this.failed = Counter.builder("outbox.failed").register(meterRegistry);
    }

    /**
     * 领取并投递。领取失败（别人在发 / 已发 / 还没到重试时间）直接返回。
     *
     * @return 是否投递成功
     */
    public boolean trySend(long id) {
        LocalDateTime now = LocalDateTime.now();
        if (mapper.claim(id, now, now.minus(STALE_CLAIM)) == 0) {
            return false;
        }
        OutboxMessage message = mapper.selectById(id);
        if (message == null) {
            return false;
        }
        String previousRequestId = MDC.get(TraceIds.REQUEST_ID);
        if (message.getRequestId() != null) {
            MDC.put(TraceIds.REQUEST_ID, message.getRequestId());
        }
        try {
            Object payload = objectMapper.readValue(message.getPayload(), Class.forName(message.getPayloadType()));
            CorrelationData correlation = new CorrelationData(String.valueOf(id));
            rabbitTemplate.convertAndSend(message.getExchangeName(), message.getRoutingKey(), payload, amqp -> {
                amqp.getMessageProperties().setMessageId(String.valueOf(id));
                return amqp;
            }, correlation);
            CorrelationData.Confirm confirm = correlation.getFuture().get(CONFIRM_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!confirm.isAck()) {
                throw new IllegalStateException("broker nack: " + confirm.getReason());
            }
            if (correlation.getReturned() != null) {
                throw new IllegalStateException("unroutable: " + correlation.getReturned().getReplyText());
            }
            mapper.markSent(id, LocalDateTime.now());
            sent.increment();
            return true;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            int attempt = (message.getAttempts() == null ? 0 : message.getAttempts()) + 1;
            mapper.markFailed(id, LocalDateTime.now().plus(backoff(attempt)), MAX_ATTEMPTS, truncate(e.toString()));
            failed.increment();
            log.warn("outbox send failed id={} rk={} attempt={}: {}", id, message.getRoutingKey(), attempt, e.toString());
            return false;
        } finally {
            if (previousRequestId == null) {
                MDC.remove(TraceIds.REQUEST_ID);
            } else {
                MDC.put(TraceIds.REQUEST_ID, previousRequestId);
            }
        }
    }

    /** 指数退避：2、4、8 … 秒，最长 5 分钟。 */
    static Duration backoff(int attempt) {
        long seconds = Math.min(300, 1L << Math.min(attempt, 9));
        return Duration.ofSeconds(seconds);
    }

    private static String truncate(String value) {
        return value.length() <= 500 ? value : value.substring(0, 500);
    }
}
