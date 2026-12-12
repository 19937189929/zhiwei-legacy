package com.zhiwei.agent.admin.consumer;

import com.zhiwei.agent.common.outbox.ConsumerIdempotency;
import com.zhiwei.agent.admin.service.OperationLogService;
import com.zhiwei.agent.common.mq.MqConstants;
import com.zhiwei.agent.common.mq.OperationLogEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;


/**
 * 写入其他服务发来的操作审计。生产者经事务消息表投递（至少一次），按 AMQP message-id 去重，
 * 避免同一次操作出现两条审计记录。
 */
@Component
public class OperationLogConsumer {

    private static final Logger log = LoggerFactory.getLogger(OperationLogConsumer.class);

    private final OperationLogService operationLogService;
    private final StringRedisTemplate redis;

    public OperationLogConsumer(OperationLogService operationLogService, StringRedisTemplate redis) {
        this.operationLogService = operationLogService;
        this.redis = redis;
    }

    @RabbitListener(queues = MqConstants.Q_ADMIN_OPERATION_LOG)
    public void onOperation(OperationLogEvent event,
                            @Header(name = AmqpHeaders.MESSAGE_ID, required = false) String messageId) {
        // 审计不能丢：写库失败时撤销去重标记并抛给容器重试，重试耗尽进入消费失败队列
        ConsumerIdempotency.runOnce(redis, "oplog", messageId, () -> operationLogService.recordEvent(event));
    }
}
