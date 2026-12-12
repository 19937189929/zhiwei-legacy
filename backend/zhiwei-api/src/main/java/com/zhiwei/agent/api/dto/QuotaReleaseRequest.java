package com.zhiwei.agent.api.dto;

import jakarta.validation.constraints.NotNull;

/**
 * 释放预占请求。流式回答失败或用户取消时调用，只归还预占额度，不记账。
 *
 * @param userId        用户 ID
 * @param reservationId 预占 ID
 */
public record QuotaReleaseRequest(@NotNull String userId, @NotNull String reservationId) {
}
