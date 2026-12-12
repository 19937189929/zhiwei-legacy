package com.zhiwei.agent.user.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 月度配额，对应表 user_quota，每个用户一行。period 形如 2026-12，跨月后第一次扣减会自动重置已用量。
 * <p>
 * 跨月不需要定时任务批量清零：读取时 period 与当前月不同就把已用量视为 0，
 * 扣减 SQL 里用 CASE 判断 period，在同一条 UPDATE 里完成"重置 + 累加"。
 */
@Data
@TableName("user_quota")
public class UserQuota {

    /** 主键，雪花 ID。 */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 所属租户。系统上下文（内部回调、种子）创建额度时必须显式赋值。 */
    private Long tenantId;

    /** 所属用户，关联 sys_user.id，唯一。 */
    private Long userId;

    /** usedTokens 所属月份，格式 yyyy-MM。 */
    private String period;

    /** 每月 Token 上限；null 表示不限（新用户默认），0 表示暂停提问，企业管理员可单独调整。 */
    private Long monthlyLimit;

    /** period 月内已消耗的 Token 数（输入 + 输出）。period 不是当前月时这个值已经过期，不能直接用。 */
    private Long usedTokens;

    /** 文档存储上限（字节），默认 100MB；运营可按用户单独扩容。 */
    private Long storageLimitBytes;

    /**
     * 已占用存储（字节）。只由 SQL 原子增减维护，不经过应用层读改写，
     * 否则两个并发上传会各自基于旧值计算，导致计数丢失。
     */
    private Long usedStorageBytes;

    /** 最近一次扣减或调整额度的时间，由数据库 ON UPDATE 维护。 */
    private LocalDateTime updatedAt;
}
