package com.zhiwei.agent.api.dto;

import java.util.List;

/**
 * 用户在 Python Agent 工具中查询到的用量信息。
 *
 * @param messages   窗口期内完成的对话轮数
 * @param tokensIn   窗口期内输入 Token
 * @param tokensOut  窗口期内输出 Token
 * @param quotaLimit 本月额度上限；不限或账号服务不可用时为 null
 * @param quotaUsed  本月已用额度；账号服务不可用时为 0
 * @param recent     窗口期内每天一个点
 */
public record UserUsageDto(
        long messages,
        long tokensIn,
        long tokensOut,
        Long quotaLimit,
        long quotaUsed,
        List<UsagePoint> recent) {
}
