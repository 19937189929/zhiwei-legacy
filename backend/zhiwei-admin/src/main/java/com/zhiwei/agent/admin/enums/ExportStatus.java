package com.zhiwei.agent.admin.enums;

/**
 * 导出任务状态，以枚举名字符串存入 export_task.status。
 * <p>
 * 流转：PENDING -> RUNNING -> DONE / FAILED；投递 MQ 失败时 PENDING 直接变为 FAILED。
 * PENDING -> RUNNING 由 ExportTaskMapper.claim 原子完成，SQL 中的字面量需与这里的枚举名保持一致。
 */
public enum ExportStatus {
    /** 已创建，等待消费者领取。 */
    PENDING,
    /** 已被消费者领取，正在生成文件。 */
    RUNNING,
    /** 文件已生成，可以下载。 */
    DONE,
    /** 投递或生成失败，原因见 export_task.error_message。 */
    FAILED
}
