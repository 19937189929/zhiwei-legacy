package com.zhiwei.agent.knowledge.entity;

import com.zhiwei.agent.knowledge.domain.TaskStatus;
import com.zhiwei.agent.knowledge.domain.TaskReason;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 文档修订任务，映射 kb_revision_task。status / reason 是枚举（数据库里存枚举名）：
 * 流转规则在 {@link TaskStatus}，标题规则在 {@link TaskReason}。
 * 来源文档上传了新版本并解析完成时，相关任务自动 DONE。
 */
@Data
@TableName("kb_revision_task")
public class KbRevisionTask {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long tenantId;
    private Long kbId;
    private Long documentId;
    private Long gapId;
    private String title;
    private TaskReason reason;
    private String detail;
    private TaskStatus status;
    private Long assigneeId;
    private Long creatorId;
    private LocalDateTime dueAt;
    private Integer escalated;
    private String resolution;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private LocalDateTime finishedAt;

    /** 未完成（待处理或处理中）。 */
    public boolean isActive() {
        return status != null && status.isActive();
    }

    /** 未完成且已过截止时间。 */
    public boolean isOverdueAt(LocalDateTime now) {
        return isActive() && dueAt != null && dueAt.isBefore(now);
    }

    public boolean isAssignedTo(Long userId) {
        return assigneeId != null && assigneeId.equals(userId);
    }

    public boolean wasEscalated() {
        return escalated != null && escalated == 1;
    }
}
