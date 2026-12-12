package com.zhiwei.agent.user.dto;

/**
 * 配额视图，同时给出 Token 与存储两部分额度。
 * <p>
 * remaining / storageRemaining 都由服务端计算，前端不要自己减，避免口径不一致。
 *
 * @param period            月份，yyyy-MM
 * @param monthlyLimit      本月 Token 上限；null 表示不限
 * @param usedTokens        本月已用 Token
 * @param remaining         Token 剩余量，最小为 0（管理员调低上限后已用量可能大于上限）；不限时为 null
 * @param storageLimitBytes 文档存储上限（字节）；null 表示不限
 * @param usedStorageBytes  已占用存储（字节）
 * @param storageRemaining  存储剩余量（字节），最小为 0；不限时为 null
 */
public record QuotaView(
        String period,
        Long monthlyLimit,
        long usedTokens,
        Long remaining,
        Long storageLimitBytes,
        long usedStorageBytes,
        Long storageRemaining) {

    /** 由额度快照构造，剩余量统一在这里计算。 */
    public static QuotaView of(com.zhiwei.agent.api.dto.UserQuotaDto quota) {
        return new QuotaView(
                quota.period(),
                quota.monthlyLimit(),
                quota.usedTokens(),
                quota.remaining(),
                quota.storageLimitBytes(),
                quota.usedStorageBytes(),
                quota.storageRemaining());
    }
}
