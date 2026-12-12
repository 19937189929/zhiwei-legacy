package com.zhiwei.agent.user.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 登录请求。这里只做非空校验，不校验格式：格式错误的用户名也应返回"用户名或密码错误"，不提示具体原因。
 *
 * @param tenantCode 企业编码，缺省为平台租户 zhiwei；用户名只在企业内唯一
 * @param username   登录名，服务端会去掉首尾空格
 * @param password   密码明文，依赖 HTTPS 保证传输安全
 */
public record LoginRequest(
        @Size(max = 32, message = "企业编码过长") String tenantCode,
        @NotBlank(message = "用户名不能为空") String username,
        @NotBlank(message = "密码不能为空") String password) {
}
