package com.zhiwei.agent.chat.dto;

import java.time.LocalDateTime;

/**
 * 会话的对外视图，用于会话列表与详情头部。
 *
 * @param id            会话 ID
 * @param kbId          绑定的知识库 ID，通用对话为 null
 * @param title         标题
 * @param mode          回答模式
 * @param messageCount  消息条数
 * @param lastMessageAt 最后一条消息时间（由毫秒时间戳转换为服务器本地时间）
 * @param createdAt     创建时间
 * @param archived      是否已归档：绑定的知识库被删除后为 true，会话只读
 */
public record ConversationView(
        String id,
        String kbId,
        String title,
        String mode,
        int messageCount,
        LocalDateTime lastMessageAt,
        LocalDateTime createdAt,
        boolean archived) {
}
