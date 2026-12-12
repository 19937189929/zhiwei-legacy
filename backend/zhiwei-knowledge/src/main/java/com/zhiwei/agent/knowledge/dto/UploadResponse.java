package com.zhiwei.agent.knowledge.dto;

import com.zhiwei.agent.knowledge.entity.KbDocument;

import java.time.LocalDateTime;

/**
 * 上传结果。前端拿到后立即展示"解析中"，再轮询列表状态。
 *
 * @param id              新文档 ID
 * @param knowledgeBaseId 所属知识库 ID
 * @param title           展示标题（文件名去掉扩展名）
 * @param fileName        原始文件名
 * @param fileSize        文件大小，单位字节
 * @param status          初始状态：新文档为 PENDING；命中已有文档时为那篇文档的当前状态
 * @param createdAt       入库时间
 * @param duplicated      是否命中了同库同内容的已有文档；为 true 时 id 指向已有文档，前端应提示"已存在相同内容"
 */
public record UploadResponse(
        String id,
        String knowledgeBaseId,
        String title,
        String fileName,
        long fileSize,
        String status,
        LocalDateTime createdAt,
        boolean duplicated) {

    /** 新上传的文档。 */
    public static UploadResponse created(KbDocument document) {
        return of(document, false);
    }

    /** 命中同库同内容的已有文档：不重复占额度、不重复解析，返回已有文档。 */
    public static UploadResponse duplicateOf(KbDocument existing) {
        return of(existing, true);
    }

    private static UploadResponse of(KbDocument document, boolean duplicated) {
        return new UploadResponse(String.valueOf(document.getId()), String.valueOf(document.getKbId()),
                document.getTitle(), document.getFileName(), document.fileSizeOrZero(), document.getStatus(),
                document.getCreatedAt(), duplicated);
    }
}
