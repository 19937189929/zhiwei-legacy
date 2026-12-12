package com.zhiwei.agent.knowledge.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 创建 / 修改知识库的请求体，用户端 {@code POST /api/knowledge/bases} 与 {@code PUT /api/knowledge/bases/{id}} 共用。
 * 修改是整体覆盖：description 传 null 会清空描述。
 *
 * @param name        知识库名称，必填，去掉首尾空白后保存，最多 60 字符
 * @param description 用途说明，可为空，最多 500 字符
 * @param visibility  可见性 PRIVATE / DEPT / TENANT，可为空（创建时默认 PRIVATE，修改时不变）；非 PRIVATE 需要共享权限
 */
public record KnowledgeBaseRequest(
        @NotBlank(message = "知识库名称不能为空")
        @Size(max = 60, message = "名称最多 60 个字符")
        String name,

        @Size(max = 500, message = "描述最多 500 个字符")
        String description,
        @Pattern(regexp = "PRIVATE|DEPT|TENANT", message = "可见性只能是 PRIVATE / DEPT / TENANT")
        String visibility) {
}
