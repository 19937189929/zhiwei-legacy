package com.zhiwei.agent.admin.config;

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
 * 导出队列。消费者是运营后台自己，队列在服务启动时声明。
 */
@Configuration(proxyBeanMethods = false)
public class ExportMqConfig {

    /** 业务交换机，与其他服务声明的参数完全一致（持久化、不自动删除），否则 RabbitMQ 会拒绝重复声明。 */
    @Bean
    public DirectExchange agentExchange() {
        return new DirectExchange(MqConstants.EXCHANGE, true, false);
    }

    /** 导出队列，持久化。没有配置死信：导出失败会在任务表里标记 FAILED，不需要再靠 MQ 重试。 */
    @Bean
    public Queue exportQueue() {
        return QueueBuilder.durable(MqConstants.Q_EXPORT_TASK).build();
    }

    /** 用路由键 RK_EXPORT_TASK 绑定到业务交换机。 */
    @Bean
    public Binding exportBinding(Queue exportQueue, DirectExchange agentExchange) {
        return BindingBuilder.bind(exportQueue).to(agentExchange).with(MqConstants.RK_EXPORT_TASK);
    }

    /** 操作审计队列：账号服务等的敏感操作经事务消息表投递到这里，由 OperationLogConsumer 写审计日志。 */
    @Bean
    public Queue operationLogQueue() {
        return QueueBuilder.durable(MqConstants.Q_ADMIN_OPERATION_LOG).build();
    }

    @Bean
    public Binding operationLogBinding(Queue operationLogQueue, DirectExchange agentExchange) {
        return BindingBuilder.bind(operationLogQueue).to(agentExchange).with(MqConstants.RK_OPERATION_LOG);
    }

    /** 消息体用 JSON，发送（RabbitTemplate）和接收（@RabbitListener）都使用这个转换器。 */
    @Bean
    public MessageConverter jsonMessageConverter(JsonMapper objectMapper) {
        return new JacksonJsonMessageConverter(objectMapper);
    }
}
