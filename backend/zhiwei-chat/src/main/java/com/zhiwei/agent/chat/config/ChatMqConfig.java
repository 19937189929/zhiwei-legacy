package com.zhiwei.agent.chat.config;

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
 * 对话服务的消息拓扑。
 * <p>
 * 本服务既是生产者（引用质量事件、站内信），也是消费者（知识库删除事件）。
 * 队列由消费方声明：这里声明 {@code agent.chat.kb-deleted}，
 * 知识服务只负责往 {@code agent.direct} 发 {@code knowledge.base.deleted}，两边参数必须一致。
 */
@Configuration(proxyBeanMethods = false)
public class ChatMqConfig {

    /** 业务交换机，与其他服务声明的参数完全一致（持久化、不自动删除）。 */
    @Bean
    public DirectExchange agentExchange() {
        return new DirectExchange(MqConstants.EXCHANGE, true, false);
    }

    /** 知识库删除事件队列。没有死信：归档是幂等 UPDATE，失败时消息会在消费者异常后按配置不重投，业务影响可控。 */
    @Bean
    public Queue knowledgeBaseDeletedQueue() {
        return QueueBuilder.durable(MqConstants.Q_CHAT_KB_DELETED).build();
    }

    @Bean
    public Binding knowledgeBaseDeletedBinding(Queue knowledgeBaseDeletedQueue, DirectExchange agentExchange) {
        return BindingBuilder.bind(knowledgeBaseDeletedQueue).to(agentExchange).with(MqConstants.RK_KB_DELETED);
    }

    /** 消息体用 JSON：跨服务、跨语言可读，也能在 RabbitMQ 管理台直接查看。 */
    @Bean
    public MessageConverter jsonMessageConverter(JsonMapper objectMapper) {
        return new JacksonJsonMessageConverter(objectMapper);
    }
}
