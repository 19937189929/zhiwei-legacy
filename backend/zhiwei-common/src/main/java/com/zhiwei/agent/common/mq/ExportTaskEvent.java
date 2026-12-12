package com.zhiwei.agent.common.mq;

/**
 * 导出任务事件。报表在消费端（RabbitMQ 监听线程）生成，接口只负责落任务并立即返回，
 * 避免大查询占用 Tomcat 请求线程。
 * <p>
 * 消息里只放任务 ID，导出参数从 export_task 表读取，保证以库里的数据为准。
 *
 * @param tenantId   发起导出的租户；导出只包含该租户的数据
 * @param taskId     export_task.id
 * @param userId     发起导出的管理员 ID
 * @param exportType 导出类型，目前只有 USAGE
 * @param requestId  发起请求的请求 ID，用于日志串联；目前发送方传 null
 */
public record ExportTaskEvent(Long tenantId, String taskId, String userId, String exportType, String requestId) {
}
