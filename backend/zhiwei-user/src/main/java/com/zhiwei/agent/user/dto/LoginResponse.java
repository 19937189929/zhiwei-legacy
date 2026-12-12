package com.zhiwei.agent.user.dto;

/**
 * 登录结果。refreshToken 不放在响应体，通过 HttpOnly Cookie 下发，JS 无法读取。
 *
 * @param accessToken 访问令牌（JWT），前端放在 Authorization: Bearer 头中
 * @param expiresIn   accessToken 有效期（秒）
 * @param user        当前用户资料，前端登录后无需再请求一次 /me
 */
public record LoginResponse(String accessToken, long expiresIn, UserProfile user) {
}
