package com.zhiwei.agent.chat.dto;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 消息的对外视图。
 *
 * @param id             消息 ID
 * @param role           小写 user / assistant
 * @param content        正文
 * @param status         STREAMING / DONE / FAILED
 * @param citations      引用来源，没有时为空列表
 * @param tokensIn       输入 token 数
 * @param tokensOut      输出 token 数
 * @param latencyMs      生成耗时，单位毫秒
 * @param model          模型名
 * @param errorMessage   失败原因
 * @param feedbackRating 当前用户对这条消息的评价：1 / -1，未评价为 0
 * @param createdAt      创建时间
 */
public record MessageView(
        String id,
        String role,
        String content,
        String status,
        List<Citation> citations,
        long tokensIn,
        long tokensOut,
        long latencyMs,
        String model,
        String errorMessage,
        int feedbackRating,
        LocalDateTime createdAt) {
}
