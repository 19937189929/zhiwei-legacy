package com.zhiwei.agent.chat.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

/**
 * 对助手回答的评价，{@code POST /api/feedback} 的请求体。
 *
 * @param messageId 助手消息 ID，必填
 * @param rating    1 有帮助 / -1 没帮助（注解允许 0，服务层会再拦截）
 * @param comment   补充说明，可为空，最多 500 字
 */
public record FeedbackRequest(
        String messageId,

        @Min(value = -1, message = "评分只能是 -1 或 1")
        @Max(value = 1, message = "评分只能是 -1 或 1")
        int rating,

        @Size(max = 500, message = "评价最多 500 字")
        String comment) {
}
