package com.zhiwei.agent.knowledge.dto;

import java.time.LocalDateTime;

/**
 * 知识库的对外视图，返回给用户端列表与详情页。
 *
 * @param id            知识库 ID（雪花 ID 转字符串，避免 JS 丢精度）
 * @param name          名称
 * @param description   描述，可能为 null
 * @param documentCount 未删除的文档数，来自冗余列 knowledge_base.document_count
 * @param visibility    可见性 PRIVATE / DEPT / TENANT
 * @param deptId        所属部门 ID，可能为 null
 * @param deptName      所属部门名称，可能为 null
 * @param ownerId       创建者 ID
 * @param ownerName     创建者名称，可能为 null
 * @param mine          是否由当前用户创建
 * @param editable      当前用户能否编辑 / 删除 / 上传 / 删除文档（创建者，或有管理权限且数据范围覆盖其部门）
 * @param createdAt     创建时间
 * @param updatedAt     最后修改时间；上传或删除文档时计数变化也会刷新它，列表按它倒序
 */
public record KnowledgeBaseView(
        String id,
        String name,
        String description,
        int documentCount,
        String visibility,
        String deptId,
        String deptName,
        String ownerId,
        String ownerName,
        boolean mine,
        boolean editable,
        LocalDateTime createdAt,
        LocalDateTime updatedAt) {
}
