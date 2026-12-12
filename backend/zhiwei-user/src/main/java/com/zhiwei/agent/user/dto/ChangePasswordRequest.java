package com.zhiwei.agent.user.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 修改密码请求。
 *
 * @param oldPassword 原密码明文，用于确认是本人操作
 * @param newPassword 新密码明文，8~64 位，不能与原密码相同（在 Service 中校验）
 */
public record ChangePasswordRequest(
        @NotBlank(message = "原密码不能为空") String oldPassword,
        @NotBlank(message = "新密码不能为空")
        @Size(min = 8, max = 64, message = "新密码长度需在 8-64 位之间")
        String newPassword) {
}
