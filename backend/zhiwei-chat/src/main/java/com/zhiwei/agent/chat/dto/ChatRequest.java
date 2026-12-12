package com.zhiwei.agent.chat.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 发起一轮流式对话，{@code POST /api/chat/stream} 的请求体。conversationId 为空时自动新建会话。
 *
 * @param conversationId 已有会话 ID；为空表示新会话
 * @param kbId           新会话绑定的知识库 ID，可为空；已有会话时忽略，以会话创建时的绑定为准
 * @param mode           回答模式 QA / ANALYZE / REPORT，为空时沿用会话的模式
 * @param question       问题，必填，最多 2000 字
 */
public record ChatRequest(
        String conversationId,
        String kbId,
        String mode,

        @NotBlank(message = "问题不能为空")
        @Size(max = 2000, message = "问题最多 2000 个字符")
        String question) {
}
