package com.zhiwei.agent.user.config;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import com.zhiwei.agent.common.mq.MqConstants;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.support.converter.JacksonJsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 通知队列拓扑。队列由消费方声明，生产者（知识服务、运营后台）只负责发送。
 * 注意：多个服务重复声明同一个 exchange 是允许的，但参数必须完全一致。
 */
@Configuration(proxyBeanMethods = false)
public class NotificationMqConfig {

    /** 业务交换机，持久化（durable = true）、不自动删除（autoDelete = false），各服务共用。 */
    @Bean
    public DirectExchange agentExchange() {
        return new DirectExchange(MqConstants.EXCHANGE, true, false);
    }

    /** 通知队列，持久化，RabbitMQ 重启后队列和其中的持久化消息仍在。 */
    @Bean
    public Queue noticeQueue() {
        return new Queue(MqConstants.Q_NOTICE, true);
    }

    /** 用路由键 RK_NOTICE 把通知队列绑定到业务交换机。Direct 交换机按路由键完全匹配投递。 */
    @Bean
    public Binding noticeBinding(Queue noticeQueue, DirectExchange agentExchange) {
        return BindingBuilder.bind(noticeQueue).to(agentExchange).with(MqConstants.RK_NOTICE);
    }

    /** 额度结算队列：对话服务结算事件，见 QuotaSettleConsumer。 */
    @Bean
    public Queue quotaSettleQueue() {
        return new Queue(MqConstants.Q_QUOTA_SETTLE, true);
    }

    @Bean
    public Binding quotaSettleBinding(Queue quotaSettleQueue, DirectExchange agentExchange) {
        return BindingBuilder.bind(quotaSettleQueue).to(agentExchange).with(MqConstants.RK_QUOTA_SETTLE);
    }

    /**
     * 消息体用 JSON 而不是 Java 序列化：跨服务、跨语言可读，也能在 RabbitMQ 管理台直接查看内容。
     * 传入 Spring 容器里的 JsonMapper（Jackson 3），日期等格式与 HTTP 接口保持一致。
     */
    @Bean
    public MessageConverter jsonMessageConverter(JsonMapper objectMapper) {
        return new JacksonJsonMessageConverter(objectMapper);
    }
}
