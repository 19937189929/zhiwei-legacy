package com.zhiwei.agent.api.dto;

/**
 * 导出用的一行用量明细。
 *
 * @param date      日期，yyyy-MM-dd
 * @param userId    用户 ID
 * @param username  用户名；对话服务返回空串，由运营后台调用账号服务补齐
 * @param messages  当天完成的对话轮数
 * @param tokensIn  当天输入 Token
 * @param tokensOut 当天输出 Token
 */
public record UsageRowDto(
        String date,
        String userId,
        String username,
        long messages,
        long tokensIn,
        long tokensOut) {
}
