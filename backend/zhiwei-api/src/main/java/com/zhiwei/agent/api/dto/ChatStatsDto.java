package com.zhiwei.agent.api.dto;

import java.util.List;

/**
 * 对话域统计。series 按日期升序返回，方便直接绘制折线/柱状图。
 *
 * @param totalConversations 会话总数（全量，不含已删除）
 * @param totalMessages      统计窗口内完成的对话轮数
 * @param tokensIn           统计窗口内输入 Token 合计
 * @param tokensOut          统计窗口内输出 Token 合计
 * @param negativeFeedback   点踩的反馈总数（全量）
 * @param avgLatencyMs       已完成助手消息的平均生成耗时（毫秒，全量）
 * @param series             统计窗口内每天一个点，没有数据的日期补 0
 */
public record ChatStatsDto(
        long totalConversations,
        long totalMessages,
        long tokensIn,
        long tokensOut,
        long negativeFeedback,
        long avgLatencyMs,
        List<ChatDailyPoint> series) {
}
