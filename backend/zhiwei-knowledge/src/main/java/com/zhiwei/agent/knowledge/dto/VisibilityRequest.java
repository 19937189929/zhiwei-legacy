package com.zhiwei.agent.knowledge.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

/**
 * 修改知识库可见性，{@code PUT /api/knowledge/bases/{id}/visibility}。
 *
 * @param visibility PRIVATE 仅自己 / DEPT 本部门及下级 / TENANT 全公司
 */
public record VisibilityRequest(
        @NotBlank(message = "可见性不能为空")
        @Pattern(regexp = "PRIVATE|DEPT|TENANT", message = "可见性只能是 PRIVATE / DEPT / TENANT")
        String visibility) {
}
