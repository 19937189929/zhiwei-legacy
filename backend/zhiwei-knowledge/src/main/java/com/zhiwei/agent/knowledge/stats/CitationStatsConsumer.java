package com.zhiwei.agent.knowledge.stats;

import com.zhiwei.agent.common.outbox.ConsumerIdempotency;
import com.zhiwei.agent.common.mq.CitationEvent;
import com.zhiwei.agent.common.mq.MqConstants;
import com.zhiwei.agent.knowledge.service.KnowledgeBaseService;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;


/**
 * 引用统计消费者：把"回答引用了哪些文档、用户是否点踩"累计到 Redis，再由定时任务刷入 MySQL。
 * <p>
 * 事件由对话服务在两条链路发出：
 * <ul>
 *   <li>回答成功生成后发布 HIT，携带该回答的全部引用文档；</li>
 *   <li>用户点踩 / 撤销点踩时发布 NEGATIVE / NEGATIVE_REVOKED。</li>
 * </ul>
 * <b>幂等</b>：RabbitMQ 至少投递一次，重复消息会让计数翻倍。这里用事件自带的 eventId
 * 做 SET NX（1 天过期），同一个事件只处理一次。
 * <p>
 * 处理失败时撤销去重标记并抛给容器退避重试，仍失败进入消费失败队列（见 ConsumerIdempotency）。
 */
@Component
public class CitationStatsConsumer {

    private final DocStatAccumulator accumulator;
    private final StringRedisTemplate redis;
    private final KnowledgeBaseService knowledgeBaseService;

    public CitationStatsConsumer(DocStatAccumulator accumulator, StringRedisTemplate redis,
                                 KnowledgeBaseService knowledgeBaseService) {
        this.accumulator = accumulator;
        this.redis = redis;
        this.knowledgeBaseService = knowledgeBaseService;
    }

    @RabbitListener(queues = MqConstants.Q_KNOWLEDGE_CITATION)
    public void onCitation(CitationEvent event) {
        if (event == null || event.eventId() == null) {
            return;
        }
        // 事件自带 eventId（来自消息 ID）：处理失败时撤销去重标记再抛出，由容器退避重试
        ConsumerIdempotency.runOnce(redis, "citation", event.eventId(), () -> {
            int citeDelta = CitationEvent.HIT.equals(event.type()) ? 1 : 0;
            int negDelta = switch (event.type()) {
                case CitationEvent.NEGATIVE -> 1;
                case CitationEvent.NEGATIVE_REVOKED -> -1;
                default -> 0;
            };
            for (String documentId : event.documentIds()) {
                accumulator.accumulate(event.tenantId(), documentId, citeDelta, negDelta, event.occurredAt());
            }
        });
    }
}
