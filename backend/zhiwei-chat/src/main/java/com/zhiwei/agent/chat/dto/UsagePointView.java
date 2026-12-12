package com.zhiwei.agent.chat.dto;

/**
 * 某一天的用量。
 *
 * @param date      日期，yyyy-MM-dd
 * @param messages  回答数
 * @param tokensIn  输入 token
 * @param tokensOut 输出 token
 */
public record UsagePointView(String date, long messages, long tokensIn, long tokensOut) {
}
