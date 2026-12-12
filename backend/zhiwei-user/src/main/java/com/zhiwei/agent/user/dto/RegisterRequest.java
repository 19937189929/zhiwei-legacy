package com.zhiwei.agent.user.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 注册请求。
 *
 * @param username 登录名，4~32 位字母、数字或下划线
 * @param password 密码明文，8~64 位
 * @param nickname 昵称，可空，最多 20 个字符；为空时取 username
 * @param email    邮箱，可空
 */
public record RegisterRequest(
        @Size(max = 32, message = "企业编码过长") String tenantCode,
        @NotBlank(message = "用户名不能为空")
        @Pattern(regexp = "^[a-zA-Z0-9_]{4,32}$", message = "用户名需为 4-32 位字母、数字或下划线")
        String username,

        @NotBlank(message = "密码不能为空")
        @Size(min = 8, max = 64, message = "密码长度需在 8-64 位之间")
        String password,

        @Size(max = 20, message = "昵称最多 20 个字符")
        String nickname,

        @Email(message = "邮箱格式不正确")
        @Size(max = 128, message = "邮箱过长")
        String email) {
}
