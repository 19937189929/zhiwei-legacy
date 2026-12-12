package com.zhiwei.agent.api.dto;

/**
 * 单日对话指标。
 *
 * @param date          日期，yyyy-MM-dd
 * @param conversations 当天新建的会话数（按 chat_conversation.created_at 统计）
 * @param messages      当天完成的对话轮数（来自 chat_usage_daily.messages）
 * @param tokensIn      当天输入 Token 合计
 * @param tokensOut     当天输出 Token 合计
 */
public record ChatDailyPoint(
        String date,
        long conversations,
        long messages,
        long tokensIn,
        long tokensOut) {
}
