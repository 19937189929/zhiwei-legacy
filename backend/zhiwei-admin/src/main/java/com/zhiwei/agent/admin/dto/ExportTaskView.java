package com.zhiwei.agent.admin.dto;

import java.time.LocalDateTime;

/**
 * 导出任务视图。不返回文件路径，下载走 /{id}/download。
 *
 * @param id           任务 ID
 * @param type         导出类型，USAGE
 * @param status       PENDING / RUNNING / DONE / FAILED
 * @param errorMessage 失败原因
 * @param createdAt    创建时间
 * @param finishedAt   结束时间，未结束为 null
 */
public record ExportTaskView(
        String id,
        String type,
        String status,
        String errorMessage,
        LocalDateTime createdAt,
        LocalDateTime finishedAt) {
}
