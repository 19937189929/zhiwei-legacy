package com.zhiwei.agent.chat.dto;

import java.util.List;

/**
 * 用户端"用量"页的数据。
 *
 * @param messages  时间窗口内的回答总数
 * @param tokensIn  输入 token 合计
 * @param tokensOut 输出 token 合计
 * @param points    按天的明细，日期正序，没有数据的日期补 0
 */
public record UsageOverview(
        long messages,
        long tokensIn,
        long tokensOut,
        List<UsagePointView> points) {
}
