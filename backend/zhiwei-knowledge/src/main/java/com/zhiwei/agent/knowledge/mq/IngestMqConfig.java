package com.zhiwei.agent.knowledge.mq;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import com.zhiwei.agent.common.mq.MqConstants;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.support.converter.JacksonJsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 文档解析的任务拓扑。
 * <pre>
 * ingest.task --失败重试30s--> ingest.retry --TTL到期--> ingest.task
 * ingest.task --reject--> agent.dlx -> ingest.dead
 * knowledge.citation --> agent.knowledge.citation   （对话服务发出，本服务累计引用质量）
 * document.deleted / index.cleanup --> agent.knowledge.index-cleanup  （本服务删 ES 索引）
 *   失败 --index.cleanup.retry--> agent.knowledge.index-cleanup.retry --TTL 30s 死信--> index.cleanup
 * </pre>
 * Python 消费 ingest.task，因此队列的声明参数（DLX、TTL）必须与 Python 端保持一致。
 * 重试队列使用固定 30s TTL，避免"逐条 TTL"在队头阻塞。
 */
@Configuration(proxyBeanMethods = false)
public class IngestMqConfig {

    /** 业务主交换机 agent.direct，持久化、不自动删除。各服务都会声明它，参数必须一致。 */
    @Bean
    public DirectExchange agentExchange() {
        return new DirectExchange(MqConstants.EXCHANGE, true, false);
    }

    /** 死信交换机 agent.dlx，接收解析任务队列里被拒绝的消息。 */
    @Bean
    public DirectExchange deadLetterExchange() {
        return new DirectExchange(MqConstants.DLX, true, false);
    }

    /**
     * 解析任务队列 agent.ingest.task，Python 消费。
     * 消息被 reject 且不重新入队时，经 agent.dlx 以 ingest.dead 路由到死信队列。
     * 注意：Python 端 aio-pika 也会声明这个队列，x-dead-letter-* 参数不一致会导致 PRECONDITION_FAILED。
     */
    @Bean
    public Queue ingestTaskQueue() {
        return QueueBuilder.durable(MqConstants.Q_INGEST_TASK)
                .deadLetterExchange(MqConstants.DLX)
                .deadLetterRoutingKey(MqConstants.RK_INGEST_DEAD)
                .build();
    }

    /**
     * 重试延迟队列 agent.ingest.retry，没有消费者。
     * 消息在这里停留 30 秒（队列级 TTL）后过期，作为死信转回 agent.direct / ingest.task，实现"延迟重投"。
     * 用队列级 TTL 而不是每条消息单独设 TTL：后者只在消息到达队头时才检查过期，
     * 队头一条长 TTL 会把后面短 TTL 的消息全部堵住。
     */
    @Bean
    public Queue ingestRetryQueue() {
        return QueueBuilder.durable(MqConstants.Q_INGEST_RETRY)
                .ttl(30_000)
                .deadLetterExchange(MqConstants.EXCHANGE)
                .deadLetterRoutingKey(MqConstants.RK_INGEST_TASK)
                .build();
    }

    /** 死信队列 agent.ingest.dead，由 {@link IngestDeadLetterConsumer} 消费，把文档置为 FAILED。 */
    @Bean
    public Queue ingestDeadQueue() {
        return QueueBuilder.durable(MqConstants.Q_INGEST_DEAD).build();
    }

    /**
     * 引用统计队列 agent.knowledge.citation，由 {@link CitationStatsConsumer} 消费。
     * 没有死信与重试：统计数字丢一两条不影响业务，重试反而会让一条坏消息反复占用消费者。
     */
    @Bean
    public Queue citationQueue() {
        return QueueBuilder.durable(MqConstants.Q_KNOWLEDGE_CITATION).build();
    }

    /** 组织目录变更队列 agent.knowledge.directory，由 DirectoryChangedConsumer 同步冗余的创建者 / 部门名称。 */
    @Bean
    public Queue directoryQueue() {
        return QueueBuilder.durable(MqConstants.Q_KNOWLEDGE_DIRECTORY).build();
    }

    @Bean
    public Binding directoryBinding(Queue directoryQueue, DirectExchange agentExchange) {
        return BindingBuilder.bind(directoryQueue).to(agentExchange).with(MqConstants.RK_DIRECTORY_CHANGED);
    }

    /** 知识缺口队列 agent.knowledge.gap，由 KnowledgeGapConsumer 聚合。 */
    @Bean
    public Queue gapQueue() {
        return QueueBuilder.durable(MqConstants.Q_KNOWLEDGE_GAP).build();
    }

    @Bean
    public Binding gapBinding(Queue gapQueue, DirectExchange agentExchange) {
        return BindingBuilder.bind(gapQueue).to(agentExchange).with(MqConstants.RK_KNOWLEDGE_GAP);
    }

    /**
     * 全文索引清理队列 agent.knowledge.index-cleanup，由 {@link IndexCleanupConsumer} 消费。
     * 绑定两个路由键：document.deleted（与 Python 的删除队列各收一份）和 index.cleanup（延迟重试到期回来的消息）。
     */
    @Bean
    public Queue indexCleanupQueue() {
        return QueueBuilder.durable(MqConstants.Q_KNOWLEDGE_INDEX_CLEANUP).build();
    }

    @Bean
    public Binding indexCleanupBinding(Queue indexCleanupQueue, DirectExchange agentExchange) {
        return BindingBuilder.bind(indexCleanupQueue).to(agentExchange).with(MqConstants.RK_DOCUMENT_DELETED);
    }

    @Bean
    public Binding indexCleanupReturnBinding(Queue indexCleanupQueue, DirectExchange agentExchange) {
        return BindingBuilder.bind(indexCleanupQueue).to(agentExchange).with(MqConstants.RK_INDEX_CLEANUP);
    }

    /**
     * 全文索引清理的延迟重试队列，没有消费者：队列级 TTL 30 秒，过期后作为死信以 index.cleanup 回到清理队列。
     * 回来时不用 document.deleted 路由键，否则 Python 的删除队列会再收一份。
     */
    @Bean
    public Queue indexCleanupRetryQueue() {
        return QueueBuilder.durable(MqConstants.Q_KNOWLEDGE_INDEX_CLEANUP_RETRY)
                .ttl(30_000)
                .deadLetterExchange(MqConstants.EXCHANGE)
                .deadLetterRoutingKey(MqConstants.RK_INDEX_CLEANUP)
                .build();
    }

    @Bean
    public Binding indexCleanupRetryBinding(Queue indexCleanupRetryQueue, DirectExchange agentExchange) {
        return BindingBuilder.bind(indexCleanupRetryQueue).to(agentExchange).with(MqConstants.RK_INDEX_CLEANUP_RETRY);
    }

    @Bean
    public Binding ingestTaskBinding(Queue ingestTaskQueue, DirectExchange agentExchange) {
        return BindingBuilder.bind(ingestTaskQueue).to(agentExchange).with(MqConstants.RK_INGEST_TASK);
    }

    @Bean
    public Binding ingestRetryBinding(Queue ingestRetryQueue, DirectExchange agentExchange) {
        return BindingBuilder.bind(ingestRetryQueue).to(agentExchange).with(MqConstants.RK_INGEST_RETRY);
    }

    @Bean
    public Binding ingestDeadBinding(Queue ingestDeadQueue, DirectExchange deadLetterExchange) {
        return BindingBuilder.bind(ingestDeadQueue).to(deadLetterExchange).with(MqConstants.RK_INGEST_DEAD);
    }

    @Bean
    public Binding citationBinding(Queue citationQueue, DirectExchange agentExchange) {
        return BindingBuilder.bind(citationQueue).to(agentExchange).with(MqConstants.RK_CITATION);
    }

    /**
     * 消息体用 JSON 序列化而不是 Java 序列化：Python 端要能直接解析，
     * 且复用 Spring 的 ObjectMapper，保持日期等格式与 HTTP 接口一致。
     */
    @Bean
    public MessageConverter jsonMessageConverter(JsonMapper objectMapper) {
        return new JacksonJsonMessageConverter(objectMapper);
    }
}
