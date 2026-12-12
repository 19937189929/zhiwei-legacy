package com.zhiwei.agent.knowledge.mq;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.amqp.support.AmqpHeaders;
import com.zhiwei.agent.common.outbox.ConsumerIdempotency;
import com.zhiwei.agent.common.mq.KnowledgeGapEvent;
import com.zhiwei.agent.common.mq.MqConstants;
import com.zhiwei.agent.knowledge.lifecycle.KnowledgeGapService;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/** 聚合知识缺口。失败抛给容器退避重试，仍失败进入消费失败队列；按消息 ID 去重。 */
@Component
public class KnowledgeGapConsumer {

    private final KnowledgeGapService gapService;
    private final StringRedisTemplate redis;

    public KnowledgeGapConsumer(KnowledgeGapService gapService, StringRedisTemplate redis) {
        this.gapService = gapService;
        this.redis = redis;
    }

    @RabbitListener(queues = MqConstants.Q_KNOWLEDGE_GAP)
    public void onGap(KnowledgeGapEvent event,
                      @Header(name = AmqpHeaders.MESSAGE_ID, required = false) String messageId) {
        // 聚合是 ON DUPLICATE KEY 累加：按消息 ID 去重，重投不会把同一次提问计两次
        ConsumerIdempotency.runOnce(redis, "gap", messageId, () -> gapService.record(event));
    }
}
