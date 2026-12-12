package com.zhiwei.agent.common.outbox;

import tools.jackson.databind.ObjectMapper;
import com.zhiwei.agent.common.concurrent.ThreadPools;
import com.zhiwei.agent.common.redis.lock.DistributedLock;
import io.micrometer.core.instrument.MeterRegistry;
import org.mybatis.spring.annotation.MapperScan;
import com.zhiwei.agent.common.mq.MqConstants;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.retry.MessageRecoverer;
import org.springframework.amqp.rabbit.retry.RepublishMessageRecovererWithConfirms;
import org.springframework.beans.factory.annotation.Value;
import com.zhiwei.agent.common.redis.RedisInfraAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.amqp.autoconfigure.RabbitAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 事务消息表装配。依赖本模块且有 RabbitTemplate 的服务自动获得 {@link OutboxPublisher} 与中继任务。
 * <p>
 * 需要在服务配置里开启 publisher confirm 与 mandatory（各服务 application.yml 已配置）：
 * <pre>
 * spring.rabbitmq.publisher-confirm-type: correlated
 * spring.rabbitmq.publisher-returns: true
 * spring.rabbitmq.template.mandatory: true
 * </pre>
 */
@AutoConfiguration(after = {RabbitAutoConfiguration.class, RedisInfraAutoConfiguration.class})
@ConditionalOnBean(RabbitTemplate.class)
@EnableScheduling
@MapperScan(basePackageClasses = OutboxMessageMapper.class)
public class OutboxAutoConfiguration {

    @Bean
    public OutboxSender outboxSender(OutboxMessageMapper mapper, RabbitTemplate rabbitTemplate,
                                     ObjectMapper objectMapper, MeterRegistry meterRegistry) {
        return new OutboxSender(mapper, rabbitTemplate, objectMapper, meterRegistry);
    }

    /** 事务提交后立即投递用的线程池：有界队列，满了直接拒绝（中继兜底），不阻塞业务线程。 */
    @Bean(destroyMethod = "shutdown")
    public ThreadPoolExecutor outboxSendExecutor() {
        ThreadPoolExecutor executor = ThreadPools.fixed("outbox-send", 2, 2000);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        return executor;
    }

    @Bean
    public OutboxPublisher outboxPublisher(OutboxMessageMapper mapper, ObjectMapper objectMapper, OutboxSender sender,
                                           ThreadPoolExecutor outboxSendExecutor,
                                           @Value("${spring.application.name}") String producer) {
        return new OutboxPublisher(mapper, objectMapper, sender, outboxSendExecutor, producer);
    }

    // ------------------------------------------------------------------ 消费失败兜底

    /** 消费失败交换机（topic），见 {@link MqConstants#FAILED_EXCHANGE}。 */
    @Bean
    public TopicExchange consumerFailedExchange() {
        return new TopicExchange(MqConstants.FAILED_EXCHANGE, true, false);
    }

    @Bean
    public Queue consumerFailedQueue() {
        return QueueBuilder.durable(MqConstants.Q_CONSUMER_FAILED).build();
    }

    @Bean
    public Binding consumerFailedBinding(Queue consumerFailedQueue, TopicExchange consumerFailedExchange) {
        return BindingBuilder.bind(consumerFailedQueue).to(consumerFailedExchange).with("#");
    }

    /**
     * 监听方法重试耗尽后的处理：把原消息连同异常栈、原交换机与路由键转发到失败交换机，并等 broker 确认后才 ack 原消息。
     * <p>
     * Spring Boot 会把唯一的 MessageRecoverer 装配进监听容器的重试拦截器（spring.rabbitmq.listener.simple.retry）。
     * 没有它时，default-requeue-rejected=false 会让失败消息被直接丢弃——事务消息表保证了"一定投递到 MQ"，
     * 消费端却一失败就丢，可靠性在最后一步断掉。
     */
    @Bean
    public MessageRecoverer consumerFailureRecoverer(RabbitTemplate rabbitTemplate) {
        return new RepublishMessageRecovererWithConfirms(rabbitTemplate, MqConstants.FAILED_EXCHANGE,
                CachingConnectionFactory.ConfirmType.CORRELATED);
    }

    @Bean
    public OutboxRelay outboxRelay(OutboxMessageMapper mapper, OutboxSender sender, DistributedLock lock,
                                   @Value("${spring.application.name}") String producer, MeterRegistry meterRegistry) {
        return new OutboxRelay(mapper, sender, lock, producer, meterRegistry);
    }
}
