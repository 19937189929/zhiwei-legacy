package com.zhiwei.agent.knowledge.dto;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 用户知识库概况，Agent 工具 list_knowledge_bases 的返回行。
 * 用可变类而不是 record：MyBatis 自动映射按列名赋值更稳妥，聚合列的数值类型也不必与构造器严格匹配。
 */
@Data
public class UserBaseRow {
    /** 知识库 ID，序列化为字符串避免 JS 精度丢失。 */
    @tools.jackson.databind.annotation.JsonSerialize(
            using = tools.jackson.databind.ser.std.ToStringSerializer.class)
    private Long id;
    /** 名称。 */
    private String name;
    /** 文档总数（冗余计数）。 */
    private Integer documentCount;
    /** 已解析、可检索的文档数。 */
    private Long readyDocuments;
    /** 解析失败的文档数。 */
    private Long failedDocuments;
    /** 最近修改时间。 */
    /** 可见性 PRIVATE / DEPT / TENANT。 */
    private String visibility;
    /** 是否由当前用户创建（否则是别人共享的）。 */
    private Boolean mine;
    private LocalDateTime updatedAt;
}
