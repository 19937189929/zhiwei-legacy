package com.zhiwei.agent.api.dto;

/**
 * 用户配额快照。period 为 yyyy-MM，跨月时由扣减逻辑自动重置。
 * <p>
 * 存储配额与 Token 配额同表同快照：上传前检查空间、删除后回补空间都读这一份数据，
 * 避免调用方为了拿两个数字发起两次内部请求。
 *
 * @param userId           用户 ID
 * @param period           当前月份 yyyy-MM
 * @param monthlyLimit     本月上限（Token）；null 表示不限，0 表示暂停提问
 * @param usedTokens       本月已用（Token），已按本月口径换算
 * @param storageLimitBytes 文档存储上限（字节）；null 表示不限
 * @param usedStorageBytes  已占用存储（字节）
 */
public record UserQuotaDto(
        String userId,
        String period,
        Long monthlyLimit,
        long usedTokens,
        Long storageLimitBytes,
        long usedStorageBytes) {

    /** 剩余额度，最小为 0；不限时为 null。 */
    public Long remaining() {
        return monthlyLimit == null ? null : Math.max(0, monthlyLimit - usedTokens);
    }

    /** 剩余存储空间（字节），最小为 0；不限时为 null。上传前用它给出更准确的提示。 */
    public Long storageRemaining() {
        return storageLimitBytes == null ? null : Math.max(0, storageLimitBytes - usedStorageBytes);
    }

    /**
     * 占位快照，用于"拿不到额度"的降级场景。
     * 保留这个工厂方法是为了让调用方不必知道 record 的参数个数，后续再加字段时只需改这里。
     */
    public static UserQuotaDto empty(String userId) {
        return new UserQuotaDto(userId, "", null, 0, null, 0);
    }
}
