package com.zhiwei.agent.knowledge.mq;

import com.zhiwei.agent.common.mq.DocumentDeletedEvent;
import com.zhiwei.agent.common.mq.MqConstants;
import com.zhiwei.agent.knowledge.search.DocumentSearchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

/**
 * 全文索引清理：消费文档删除事件，删除 ES 里这篇文档的索引；ES 不可用时进延迟队列，30 秒后再试。
 * <pre>
 * agent.direct --document.deleted--> agent.knowledge.index-cleanup（本类）
 *     失败 --index.cleanup.retry--> agent.knowledge.index-cleanup.retry（TTL 30s，没有消费者）
 *     到期 --死信 index.cleanup--> agent.knowledge.index-cleanup
 * </pre>
 * 为什么不用监听容器自带的本地重试（1s → 3s → 9s）：ES 重启一次要半分钟以上，本地重试十几秒就耗尽，
 * 消息进消费失败队列后只能人工重放。延迟队列按 30 秒间隔最多试 {@link #MAX_ATTEMPTS} 次（约 10 分钟），
 * 覆盖一次 ES 重启 / 滚动升级；仍失败就确认掉消息、只记告警，由 {@code SearchIndexReconciler} 每小时对账兜底。
 * <p>
 * 删除事件经事务消息表与业务删除一起提交（删除文档、版本被取代都会发），所以只要删除生效，这里一定会收到；
 * ES 删除是幂等的（不存在也算成功），重复投递、与提交后的快速删除重复执行都没有副作用。
 * 删除与取代都是终态，已删的索引不会被重新写回，重试晚一点执行也不会删掉仍在用的文档。
 */
@Component
public class IndexCleanupConsumer {

    private static final Logger log = LoggerFactory.getLogger(IndexCleanupConsumer.class);
    /** 记录第几次尝试的消息头；首次投递没有这个头，按第 1 次算。 */
    static final String ATTEMPT_HEADER = "x-zw-cleanup-attempt";
    /** 最多尝试次数（含首次）：间隔 30 秒，共约 10 分钟。 */
    static final int MAX_ATTEMPTS = 20;

    private final DocumentSearchService searchService;
    private final RabbitTemplate rabbitTemplate;

    public IndexCleanupConsumer(DocumentSearchService searchService, RabbitTemplate rabbitTemplate) {
        this.searchService = searchService;
        this.rabbitTemplate = rabbitTemplate;
    }

    @RabbitListener(queues = MqConstants.Q_KNOWLEDGE_INDEX_CLEANUP)
    public void onDeleted(DocumentDeletedEvent event, Message message) {
        Long documentId = parseId(event);
        if (documentId == null) {
            log.warn("bad document.deleted message for index cleanup: {}", event);
            return;
        }
        int attempt = attemptOf(message);
        try {
            searchService.delete(documentId);
            if (attempt > 1) {
                log.info("document index deleted after {} attempts: {}", attempt, documentId);
            }
        } catch (Exception e) {
            if (attempt >= MAX_ATTEMPTS) {
                // 不抛出：抛出会进消费失败队列等人工重放，而对账会自动清掉它，没必要占用人工
                log.error("delete document index gave up after {} attempts, reconciler will clean it: {}",
                        attempt, documentId, e);
                return;
            }
            log.warn("delete document index failed (attempt {}/{}), retry in 30s: {} - {}",
                    attempt, MAX_ATTEMPTS, documentId, e.toString());
            // 转发失败（MQ 刚好也断了）会抛出，交给监听容器的本地重试 / 消费失败队列，消息不会丢
            rabbitTemplate.convertAndSend(MqConstants.EXCHANGE, MqConstants.RK_INDEX_CLEANUP_RETRY, event, m -> {
                m.getMessageProperties().setHeader(ATTEMPT_HEADER, attempt + 1);
                return m;
            });
        }
    }

    static Long parseId(DocumentDeletedEvent event) {
        if (event == null || event.documentId() == null || !event.documentId().matches("\\d{1,19}")) {
            return null;
        }
        try {
            return Long.valueOf(event.documentId());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static int attemptOf(Message message) {
        Object value = message == null ? null : message.getMessageProperties().getHeader(ATTEMPT_HEADER);
        if (value instanceof Number number) {
            return Math.max(1, number.intValue());
        }
        if (value != null) {
            try {
                return Math.max(1, Integer.parseInt(value.toString()));
            } catch (NumberFormatException ignored) {
                // 非法的头按首次处理
            }
        }
        return 1;
    }
}
