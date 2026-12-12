package com.zhiwei.agent.knowledge.dto;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 知识库列表查询的结果行：knowledge_base 的字段 + 所属部门名称 + 创建者名称（XML 关联查询填充）。
 */
@Data
public class KnowledgeBaseRow {
    private Long id;
    private Long ownerId;
    private Long deptId;
    private String visibility;
    private String name;
    private String description;
    private Integer documentCount;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private String deptName;
    private String ownerName;
}
