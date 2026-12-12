package com.zhiwei.agent.user.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;

/** 个人访问令牌（MCP 接入）的请求与视图。 */
public final class ApiTokenDtos {

    private ApiTokenDtos() {
    }

    /**
     * 创建令牌。
     *
     * @param name          名字，如"Cursor 笔记本"
     * @param expiresInDays 有效天数；为空表示永不过期
     */
    public record CreateRequest(
            @NotBlank @Size(max = 32) String name,
            @Min(1) @Max(365) Integer expiresInDays) {
    }

    /**
     * 令牌列表项。不包含原文，也不包含摘要。
     *
     * @param id          令牌 ID，字符串形式
     * @param name        名字
     * @param tokenPrefix 原文前 8 位，方便用户对上自己保存的令牌
     * @param expiresAt   过期时间，null 表示永不过期
     * @param lastUsedAt  最近使用时间，从未使用为 null
     * @param createdAt   创建时间
     */
    public record View(
            String id,
            String name,
            String tokenPrefix,
            LocalDateTime expiresAt,
            LocalDateTime lastUsedAt,
            LocalDateTime createdAt) {
    }

    /**
     * 创建结果：令牌原文只在这里出现一次，之后无法再查看。
     *
     * @param token 令牌原文，形如 {@code zw_pat_...}
     * @param view  列表项
     */
    public record Created(String token, View view) {
    }
}
