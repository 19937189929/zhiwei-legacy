package com.zhiwei.agent.api.dto;

/**
 * 账号维度的汇总，用于后台概览卡片。
 *
 * @param totalUsers    累计注册用户
 * @param newUsers7d    近 7 天新增
 * @param activeUsers30d 近 30 天登录过的用户数（以 sys_user.last_login_at 为准）
 */
public record UserStatsDto(long totalUsers, long newUsers7d, long activeUsers30d) {
}
