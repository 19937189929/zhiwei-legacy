package com.zhiwei.agent.admin.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 导出任务。接口只落任务并投递 MQ，实际文件生成在独立线程池中完成。
 */
@Data
@TableName("export_task")
public class ExportTask {

    /** 主键，雪花 ID，同时作为 MQ 消息里的 taskId 和导出文件名。 */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 发起导出的管理员 ID。 */
    private Long userId;
    /** 导出类型，目前只有 USAGE（按天、按用户的用量明细）。 */
    private String type;
    /** 导出参数 JSON，USAGE 为 {"start":"yyyy-MM-dd","end":"yyyy-MM-dd"}，起止日期都包含。 */
    private String params;

    /** PENDING 排队 / RUNNING 生成中 / DONE 完成 / FAILED 失败。消费端只处理 PENDING。 */
    private String status;
    /** 生成的文件相对于 agent.export.root 的路径，只在 DONE 时有值；存相对路径，迁移目录后数据仍可用。 */
    private String filePath;
    /** 失败原因，只在 FAILED 时有值。 */
    private String errorMessage;
    /** 任务创建时间。 */
    private LocalDateTime createdAt;
    /** 任务结束时间（DONE 或 FAILED），未结束为 null。 */
    private LocalDateTime finishedAt;
}
