package com.zhiwei.agent.api.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * 预占结算请求。释放预占并按实际消耗记账；即使实际值大于预占值也照实记录，
 * 因为回答已经生成，Token 已经花出去了。
 *
 * @param userId        用户 ID
 * @param reservationId 预占 ID
 * @param tokens        实际消耗的 Token 数
 */
public record QuotaSettleRequest(@NotNull String userId, @NotNull String reservationId, @Min(0) long tokens) {
}
