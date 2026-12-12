package com.zhiwei.agent.common.mq;

/**
 * 操作审计事件：其他服务里的敏感操作（改角色权限、调整成员、开通 / 停用租户……）发给运营服务落审计日志。
 * <p>
 * 为什么不直接写表：sys_operation_log 属于运营服务，账号服务直接写它就是跨服务写库；
 * 经事务消息表投递还保证了"操作提交了，审计一定会到"——审计丢失比审计延迟几秒严重得多。
 *
 * @param tenantId     操作所在租户
 * @param operatorId   操作人
 * @param operatorName 操作人展示名
 * @param action       动作，如"分配角色菜单"
 * @param target       请求路径
 * @param detail       参数摘要（已脱敏、截断）
 * @param ip           客户端 IP（仅供参考）
 * @param occurredAt   发生时间，epoch 毫秒
 */
public record OperationLogEvent(Long tenantId, Long operatorId, String operatorName, String action, String target,
                                String detail, String ip, long occurredAt) {
}
