package com.zhiwei.agent.api.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * Token 额度预占请求。对话开始前先按预估消耗预占，结束后按实际值结算，
 * 这样多个并发提问不会各自看到"还有余额"而一起超支。
 *
 * @param userId 用户 ID，字符串形式
 * @param tokens 预估消耗的 Token 数；只用于预占，最终记账以结算时的实际值为准
 */
public record QuotaReserveRequest(@NotNull String userId, @Min(0) int tokens) {
}
