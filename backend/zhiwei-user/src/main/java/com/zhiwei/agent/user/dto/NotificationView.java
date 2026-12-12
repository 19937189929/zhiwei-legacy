package com.zhiwei.agent.user.dto;

import java.time.LocalDateTime;

/**
 * 通知视图。
 *
 * @param id        通知 ID，字符串形式
 * @param type      分类，如 DOCUMENT
 * @param title     标题
 * @param content   正文
 * @param read      是否已读，由 read_flag 转换而来
 * @param createdAt 通知生成时间
 */
public record NotificationView(
        String id,
        String type,
        String title,
        String content,
        boolean read,
        LocalDateTime createdAt) {
}
