package com.zhiwei.agent.user.dto;

import java.time.LocalDateTime;

/**
 * 当前用户信息。不包含 passwordHash。
 *
 * @param id        用户 ID，字符串形式
 * @param username  登录名
 * @param nickname  昵称
 * @param email     邮箱，可能为 null
 * @param avatar    头像 URL，可能为 null
 * @param role      USER 或 ADMIN，前端据此决定是否显示运营后台入口
 * @param status    1 正常，0 停用
 * @param createdAt 注册时间
 */
public record UserProfile(
        String id,
        String username,
        String nickname,
        String email,
        String avatar,
        String role,
        String tenantId,
        String tenantName,
        String deptId,
        int status,
        LocalDateTime createdAt) {
}
