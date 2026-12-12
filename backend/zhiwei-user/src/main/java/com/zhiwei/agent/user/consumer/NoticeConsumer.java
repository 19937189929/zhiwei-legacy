package com.zhiwei.agent.user.consumer;

import com.zhiwei.agent.common.outbox.ConsumerIdempotency;
import com.zhiwei.agent.common.mq.MqConstants;
import com.zhiwei.agent.common.mq.NoticeEvent;
import com.zhiwei.agent.user.service.NotificationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.handler.annotation.Header;

import org.springframework.stereotype.Component;

/**
 * 站内信消费者。
 * <p>
 * 失败处理：写库失败时撤销去重标记、抛给容器，按配置退避重试（1s → 3s → 9s），
 * 仍失败则转发到消费失败队列 agent.consumer.failed 留存，可排查后重放；不会无限重投，也不会静默丢弃。
 * <p>
 * 幂等：生产者经事务消息表投递，语义是"至少一次"，同一条通知可能到达两次。
 * 消息的 AMQP message-id 是事务消息表的行 ID，用 Redis SET NX 去重（保留 1 天），见 ConsumerIdempotency。
 */
@Component
public class NoticeConsumer {

    private static final Logger log = LoggerFactory.getLogger(NoticeConsumer.class);


    private final NotificationService notificationService;
    private final StringRedisTemplate redis;

    public NoticeConsumer(NotificationService notificationService, StringRedisTemplate redis) {
        this.notificationService = notificationService;
        this.redis = redis;
    }

    /**
     * 消费通知事件。消息体是 JSON，由 NotificationMqConfig 中的 Jackson 转换器反序列化成 NoticeEvent。
     * 异常在这里被吞掉，方法正常返回，Spring AMQP 就会确认（ack）这条消息，不会重新投递。
     */
    @RabbitListener(queues = MqConstants.Q_NOTICE)
    public void onNotice(NoticeEvent event,
                         @Header(name = AmqpHeaders.MESSAGE_ID, required = false) String messageId) {
        // 失败时撤销去重标记并抛给容器：退避重试，仍失败转入消费失败队列，不再"记一行日志就丢掉"
        ConsumerIdempotency.runOnce(redis, "notice", messageId, () -> notificationService.deliver(
                event.tenantId(), event.userId(), event.type(), event.title(), event.content()));
    }
}
