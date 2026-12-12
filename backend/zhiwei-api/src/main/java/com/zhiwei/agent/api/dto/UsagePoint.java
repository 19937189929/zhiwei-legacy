package com.zhiwei.agent.api.dto;

/**
 * 某天的用量点，供 Python 的 workspace_usage 工具使用。
 *
 * @param date     日期，yyyy-MM-dd
 * @param messages 当天完成的对话轮数
 * @param tokens   当天输入加输出的 Token 合计
 */
public record UsagePoint(String date, long messages, long tokens) {
}
