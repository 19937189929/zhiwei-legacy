package com.zhiwei.agent.api.dto;

import java.time.LocalDateTime;

/**
 * 用户概要，供运营后台列表与看板使用。
 * 不包含密码、刷新令牌等敏感字段。
 *
 * @param id                用户 ID
 * @param username          登录名
 * @param nickname          昵称
 * @param email             邮箱
 * @param role              USER / ADMIN
 * @param status            1 正常，0 停用
 * @param monthlyTokenLimit 月度额度上限；null 表示不限
 * @param usedTokens        本月已用额度，已按本月口径换算（跨月后未扣减前为 0）
 * @param lastLoginAt       最近登录时间
 * @param createdAt         注册时间
 */
public record UserSummaryDto(
        String id,
        String username,
        String nickname,
        String email,
        String role,
        int status,
        Long monthlyTokenLimit,
        long usedTokens,
        LocalDateTime lastLoginAt,
        LocalDateTime createdAt) {
}
