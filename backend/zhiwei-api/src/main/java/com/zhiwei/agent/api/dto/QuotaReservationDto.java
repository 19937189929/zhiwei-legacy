package com.zhiwei.agent.api.dto;

/**
 * 预占结果。reservationId 是不透明字符串，对话结束时原样回传给结算或释放接口；
 * 其余字段是预占成功那一刻的额度快照，方便调用方更新界面而无需再查一次。
 *
 * @param userId        用户 ID
 * @param reservationId 预占 ID，结算 / 释放时使用
 * @param reservedTokens 当前全部有效预占之和（含本次）
 * @param monthlyLimit  本月上限；null 表示不限
 * @param usedTokens    本月已用（不含预占）
 */
public record QuotaReservationDto(
        String userId,
        String reservationId,
        long reservedTokens,
        Long monthlyLimit,
        long usedTokens) {
}
