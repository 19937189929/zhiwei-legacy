package com.zhiwei.agent.admin.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import tools.jackson.databind.annotation.JsonSerialize;
import tools.jackson.databind.ser.std.ToStringSerializer;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 运营操作审计。只记录管理端写操作，不记录读请求，避免日志表被浏览行为淹没。
 */
@Data
@TableName("sys_operation_log")
public class OperationLog {

    /**
     * 主键，雪花 ID。这个实体直接作为接口返回值（没有单独的视图类），
     * 所以用 ToStringSerializer 把 Long 序列化成字符串，防止前端精度丢失。
     */
    @TableId(type = IdType.ASSIGN_ID)
    @JsonSerialize(using = ToStringSerializer.class)
    private Long id;

    /** 所属租户。请求线程里由租户拦截器补列；审计事件的消费者（系统上下文）显式赋值。 */
    @JsonSerialize(using = ToStringSerializer.class)
    private Long tenantId;

    /** 操作人 ID；没有登录上下文时为 null。注意它没有加 ToStringSerializer，前端只做展示，不拿它做查询。 */
    private Long operatorId;
    /** 操作人展示名快照（优先昵称）。保存快照而不是关联查询，用户改名后审计记录仍保留当时的名字。 */
    private String operatorName;
    /** 操作名称，取自 @AuditLog 的值。 */
    private String action;
    /** 请求 URI，例如 /api/admin/users/123。 */
    private String target;
    /** 方法名与参数的 toString，截断到 1000 字。 */
    private String detail;
    /** 客户端 IP，优先取 X-Forwarded-For 的第一个地址。 */
    private String ip;
    /** 操作时间。 */
    private LocalDateTime createdAt;
}
