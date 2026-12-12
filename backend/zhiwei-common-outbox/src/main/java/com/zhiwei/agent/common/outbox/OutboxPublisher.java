package com.zhiwei.agent.common.outbox;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.util.TraceIds;
import org.slf4j.MDC;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.concurrent.Executor;

/**
 * 业务代码发消息的唯一入口：{@code outbox.publish(exchange, routingKey, event)}。
 * <p>
 * 解决的问题：以前是"写库 → convertAndSend"，两步不在一个事务里——
 * 数据库提交了但 MQ 恰好不可用，消息就丢了（文档永远停在"待解析"）；
 * 反过来先发消息再提交，事务回滚了消息却已经发出去（下游处理一条不存在的数据）。
 * <p>
 * 现在消息先作为一行写进 sys_outbox_message：
 * <ul>
 *   <li>在事务里调用：消息行与业务数据同一个事务提交或回滚，<b>提交之后</b>才异步尝试立即投递；</li>
 *   <li>不在事务里调用：插入即生效，马上异步投递；</li>
 *   <li>立即投递失败（MQ 不可用）也没关系：{@link OutboxRelay} 每几秒扫描一次，按指数退避重试直到 Broker 确认。</li>
 * </ul>
 * 代价是"至少一次"投递：极端情况下（发出后、标记 SENT 前进程崩溃）同一条消息会再发一次，
 * 所以消费者必须幂等——消息的 AMQP message-id 就是这一行的 ID，可用来去重。
 */
public class OutboxPublisher {

    private final OutboxMessageMapper mapper;
    private final ObjectMapper objectMapper;
    private final OutboxSender sender;
    private final Executor sendExecutor;
    private final String producer;

    public OutboxPublisher(OutboxMessageMapper mapper, ObjectMapper objectMapper, OutboxSender sender,
                           Executor sendExecutor, String producer) {
        this.mapper = mapper;
        this.objectMapper = objectMapper;
        this.sender = sender;
        this.sendExecutor = sendExecutor;
        this.producer = producer;
    }

    /**
     * 记录一条待发消息。
     *
     * @return 消息 ID（也是 AMQP message-id）
     */
    public long publish(String exchange, String routingKey, Object payload) {
        OutboxMessage message = new OutboxMessage();
        message.setId(IdWorker.getId());
        message.setProducer(producer);
        message.setTenantId(TenantContext.get());
        message.setExchangeName(exchange);
        message.setRoutingKey(routingKey);
        message.setPayloadType(payload.getClass().getName());
        message.setPayload(toJson(payload));
        message.setStatus(OutboxMessage.PENDING);
        message.setAttempts(0);
        LocalDateTime now = LocalDateTime.now();
        message.setNextRetryAt(now);
        message.setCreatedAt(now);
        message.setRequestId(MDC.get(TraceIds.REQUEST_ID));
        mapper.insert(message);

        long id = message.getId();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            // 事务提交后再投递：回滚时这行消息不存在，自然也不会发出去
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    sendSoon(id);
                }
            });
        } else {
            sendSoon(id);
        }
        return id;
    }

    /** 异步立即投递一次；线程池满了也不要紧，交给中继兜底。 */
    private void sendSoon(long id) {
        try {
            sendExecutor.execute(() -> sender.trySend(id));
        } catch (RuntimeException ignored) {
            // 拒绝执行：中继会在下一轮扫到它
        }
    }

    private String toJson(Object payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("消息体无法序列化：" + payload.getClass().getName(), e);
        }
    }
}
