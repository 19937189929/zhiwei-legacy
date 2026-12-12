package com.zhiwei.agent.knowledge.mq;

import com.zhiwei.agent.common.mq.IngestTaskEvent;
import com.zhiwei.agent.common.mq.MqConstants;
import com.zhiwei.agent.knowledge.service.DocumentIngestService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/**
 * 死信处理。消息被拒（通常是 Python 进程异常退出、消息格式错误）会进入死信队列，
 * 这里把文档置为 FAILED，避免前端一直停在"解析中"。
 * <p>
 * 正常的解析失败走 HTTP 回调与 TTL 重试队列，不会进死信；进到这里说明 Python 连回调都没能发出。
 */
@Component
public class IngestDeadLetterConsumer {

    private static final Logger log = LoggerFactory.getLogger(IngestDeadLetterConsumer.class);

    private final DocumentIngestService ingestService;

    public IngestDeadLetterConsumer(DocumentIngestService ingestService) {
        this.ingestService = ingestService;
    }

    /**
     * 消费 agent.ingest.dead，把文档落成 FAILED。落库失败就抛出：容器本地退避重试 4 次，仍失败转发到
     * 消费失败队列 agent.consumer.failed 留存待重放（不重新入队，不会死循环）；吞掉异常文档会永远停在"排队中"。
     */
    @RabbitListener(queues = MqConstants.Q_INGEST_DEAD)
    public void onDeadLetter(IngestTaskEvent event) {
        log.error("ingest task dead-lettered: doc={} attempt={}", event.documentId(), event.attempt());
        // 落 FAILED 失败就抛给容器重试：否则文档会永远停在"排队中"
        ingestService.markDeadLetter(event.documentId());
    }
}
