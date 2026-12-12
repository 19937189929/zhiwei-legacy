package com.zhiwei.agent.common.mq;

/**
 * 额度结算事件，对话服务 -> 账号服务。
 * <p>
 * 对话结束时，对话服务在"保存回答"的同一个事务里写入事务消息表：回答存下来了，结算就一定会被投递。
 * 账号服务按 {@code messageId} 做数据库级去重（结算记录表主键），重复投递不会重复记账，
 * 从而做到每条回答恰好记账一次。
 *
 * @param tenantId      租户
 * @param userId        提问用户
 * @param reservationId 对话开始时的额度预占 ID；账号服务降级时可能为空
 * @param messageId     助手消息 ID，结算的幂等键
 * @param tokens        实际消耗的 Token（输入 + 输出）
 * @param occurredAt    发生时间，epoch 毫秒
 */
public record QuotaSettleEvent(Long tenantId, String userId, String reservationId, String messageId, long tokens,
                               long occurredAt) {
}
