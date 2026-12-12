package com.zhiwei.agent.chat.dto;

import jakarta.validation.constraints.Size;

/**
 * 显式创建空会话的请求体。前端通常不调用它，而是直接发起对话让服务端自动建会话。
 *
 * @param kbId  绑定的知识库 ID，可为空；不为空时会校验属于当前用户
 * @param title 标题，可为空（默认"新的对话"），最多 80 字
 * @param mode  回答模式，为空或非法值按 QA 处理
 */
public record CreateConversationRequest(
        String kbId,
        @Size(max = 80, message = "标题最多 80 个字符") String title,
        String mode) {
}
