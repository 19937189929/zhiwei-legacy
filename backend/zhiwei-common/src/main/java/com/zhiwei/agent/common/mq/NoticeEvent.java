package com.zhiwei.agent.common.mq;

/**
 * 站内信事件。userId 为空表示广播（仅限 tenantId 租户内），由消费方展开成每人一条。
 * 字段与 sys_notification 表一一对应，消费方直接落库。
 * <p>
 * 消费者运行在系统上下文（没有租户），必须按消息里的 tenantId 写库。
 *
 * @param tenantId 租户 ID
 * @param userId   接收人 ID；null 表示租户内广播
 * @param type     通知分类，如 DOCUMENT
 * @param title    标题，最长 160 字符
 * @param content  正文，纯文本，最长 1000 字符
 */
public record NoticeEvent(Long tenantId, String userId, String type, String title, String content) {

    /** 发给单个用户。 */
    public static NoticeEvent toUser(Long tenantId, String userId, String type, String title, String content) {
        return new NoticeEvent(tenantId, userId, type, title, content);
    }

    /** 广播给租户内所有正常状态的用户。 */
    public static NoticeEvent broadcast(Long tenantId, String type, String title, String content) {
        return new NoticeEvent(tenantId, null, type, title, content);
    }
}
