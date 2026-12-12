package com.zhiwei.agent.user.consumer;

import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.mq.MqConstants;
import com.zhiwei.agent.common.mq.QuotaSettleEvent;
import com.zhiwei.agent.user.service.QuotaService;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/**
 * 额度结算消费者。
 * <p>
 * 对话服务在保存回答的同一个事务里把结算事件写进事务消息表，这里消费并记账。
 * 幂等不依赖 Redis，而是数据库里的结算记录主键（助手消息 ID），与记账同一个事务：
 * 重复投递、消费重试都只会记一次账。异常抛给容器退避重试，仍失败进入消费失败队列，账不会静默丢失。
 */
@Component
public class QuotaSettleConsumer {

    private final QuotaService quotaService;

    public QuotaSettleConsumer(QuotaService quotaService) {
        this.quotaService = quotaService;
    }

    @RabbitListener(queues = MqConstants.Q_QUOTA_SETTLE)
    public void onSettle(QuotaSettleEvent event) {
        if (event == null || event.userId() == null || event.messageId() == null) {
            return;
        }
        // 消费者运行在系统上下文：以事件里的租户身份执行，额度与用量的 SQL 限定在该租户
        TenantContext.runAs(event.tenantId(), () -> quotaService.settle(event));
    }
}
