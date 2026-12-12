package com.zhiwei.agent.api.dto;

import java.time.LocalDateTime;

/**
 * 用户反馈（运营视角）。question / answerPreview 是消息快照，避免消息被删后无法判断上下文。
 *
 * @param id             反馈 ID
 * @param messageId      被评价的助手消息 ID
 * @param conversationId 所属会话 ID
 * @param userId         评价人 ID
 * @param username       评价人展示名（提交时的昵称快照）
 * @param rating         1 赞，-1 踩
 * @param comment        用户补充说明
 * @param question       对应提问的快照，最多 500 字
 * @param answerPreview  回答前 300 字快照
 * @param handled        是否已处理
 * @param handleNote     运营处理备注
 * @param createdAt      首次提交时间（用户修改评价时不变）
 * @param handledAt      处理时间，未处理为 null
 */
public record FeedbackDto(
        String id,
        String messageId,
        String conversationId,
        String userId,
        String username,
        int rating,
        String comment,
        String question,
        String answerPreview,
        boolean handled,
        String handleNote,
        LocalDateTime createdAt,
        LocalDateTime handledAt) {
}
