package com.zhiwei.agent.user.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Size;

/**
 * 修改资料请求，所有字段可空，null 表示不修改。
 *
 * @param nickname 昵称，1~20 个字符
 * @param email    邮箱，传空串表示清空
 * @param avatar   头像 URL，传空串表示清空
 */
public record UpdateProfileRequest(
        @Size(min = 1, max = 20, message = "昵称长度需在 1-20 之间") String nickname,
        @Email(message = "邮箱格式不正确") @Size(max = 128) String email,
        @Size(max = 255) String avatar) {
}
