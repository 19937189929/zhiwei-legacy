package com.zhiwei.agent.common.enums;

/**
 * 站内通知分类。以枚举名字符串写入 NoticeEvent.type 与 sys_notification.type，前端据此选择图标。
 */
public enum NoticeType {
    /** 文档解析完成或失败。 */
    DOCUMENT,
    /** 月度 Token 额度使用达到 80% / 100% 的预警，每个阈值每月只提醒一次。 */
    QUOTA,
    /** 账号安全：连续输错密码被锁定、密码被修改、账号被停用等。 */
    SECURITY,
    /** 知识库变更引起的联动，例如知识库删除后相关会话被归档。 */
    KNOWLEDGE
}
