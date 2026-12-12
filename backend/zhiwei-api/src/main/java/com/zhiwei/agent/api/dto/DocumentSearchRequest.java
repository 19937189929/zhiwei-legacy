package com.zhiwei.agent.api.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * 全文检索请求。
 *
 * @param keyword         检索词，最长 100 字符
 * @param knowledgeBaseId 限定知识库，可为空
 * @param limit           期望返回条数，0 表示使用服务端默认值，最大 20
 * @param ownerId         限定文档所有者。Agent 工具调用时由 Python 传入当前提问用户，
 *                        保证模型只能"看到"该用户自己的文档；为空时不按所有者过滤（仅限运营场景）
 */
public record DocumentSearchRequest(
        @NotBlank(message = "检索词不能为空") @Size(max = 100, message = "检索词最多 100 个字符") String keyword,
        String knowledgeBaseId,
        @PositiveOrZero @Max(20) int limit,
        String ownerId) {
}
