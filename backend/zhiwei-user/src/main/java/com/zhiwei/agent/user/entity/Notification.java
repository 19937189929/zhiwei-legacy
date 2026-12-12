package com.zhiwei.agent.user.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.zhiwei.agent.common.db.entity.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 站内通知。解析完成、解析失败、系统公告都走这张表，前端按未读数轮询。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sys_notification")
public class Notification extends BaseEntity {

    /** 所属租户。消费者在系统上下文中运行，按消息里的 tenantId 显式赋值。 */
    private Long tenantId;
    /** 接收人，关联 sys_user.id。 */
    private Long userId;
    /** 通知分类，取自 NoticeEvent.type；目前文档解析完成或失败使用 DOCUMENT，前端据此选图标。 */
    private String type;
    /** 标题，最长 160 字符。 */
    private String title;
    /** 正文，纯文本，最长 1000 字符。 */
    private String content;
    /** 已读标记：0 未读，1 已读。不用 Boolean 是为了与 TINYINT 列及其他状态字段保持一致。 */
    private Integer readFlag;
}
