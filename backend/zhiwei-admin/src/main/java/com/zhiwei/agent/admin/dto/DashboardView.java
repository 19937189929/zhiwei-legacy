package com.zhiwei.agent.admin.dto;

import com.zhiwei.agent.api.dto.ChatDailyPoint;

import java.util.List;

/**
 * 运营看板聚合结果。任一上游不可用时用零值兜底，并在 warnings 里说明，
 * 保证看板整体可用，而不是一个服务挂掉整页报错。
 *
 * @param totalUsers         账号总数
 * @param newUsers7d         近 7 天新注册
 * @param activeUsers30d     近 30 天有登录
 * @param knowledgeBases     知识库总数
 * @param documents          文档总数
 * @param readyDocuments     解析完成、可检索的文档数
 * @param failedDocuments    解析失败的文档数
 * @param chunks             全部文档的分块总数
 * @param totalConversations 会话总数（全量）
 * @param totalMessages      近 14 天完成的对话轮数
 * @param tokensIn           近 14 天输入 Token
 * @param tokensOut          近 14 天输出 Token
 * @param negativeFeedback   负面反馈总数（全量）
 * @param avgLatencyMs       助手回答的平均耗时（毫秒）
 * @param series             近 14 天每日曲线，空白日期已补 0
 * @param warnings           不可用上游的说明，正常时为空列表
 */
public record DashboardView(
        long totalUsers,
        long newUsers7d,
        long activeUsers30d,
        long knowledgeBases,
        long documents,
        long readyDocuments,
        long failedDocuments,
        long chunks,
        long totalConversations,
        long totalMessages,
        long tokensIn,
        long tokensOut,
        long negativeFeedback,
        long avgLatencyMs,
        List<ChatDailyPoint> series,
        List<String> warnings) {
}
