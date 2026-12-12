package com.zhiwei.agent.api.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * 扣减配额请求。tokens 为本次对话实际消耗（输入 + 输出）。
 *
 * @param userId 用户 ID，字符串形式
 * @param tokens 本次消耗的 Token 数，为 0 时不扣减，只返回当前额度
 */
public record QuotaDeductRequest(@NotNull String userId, @Min(0) long tokens) {
}
