package com.zhiwei.agent.user.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 部门额度分配，映射 sys_dept_quota。上限约束的是"本部门及全部下级部门成员"的用量之和；
 * 没有记录表示不单独限制（仍受上级部门与企业总池约束）。
 */
@Data
@TableName("sys_dept_quota")
public class SysDeptQuota {
    @TableId(type = IdType.INPUT)
    private Long deptId;
    private Long tenantId;
    private Long monthlyLimit;
    private Long updatedBy;
    private LocalDateTime updatedAt;
}
