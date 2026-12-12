package com.zhiwei.agent.api.dto;

import java.time.LocalDateTime;

/**
 * 文档概要（运营视角）。content 不进列表，避免把大字段带出来。
 *
 * @param id                文档 ID
 * @param knowledgeBaseId   所属知识库 ID
 * @param knowledgeBaseName 所属知识库名称，知识库已删除时可能为空
 * @param ownerId           上传者 ID
 * @param title             展示标题
 * @param fileName          原始文件名
 * @param fileType          扩展名：pdf / docx / md / txt
 * @param fileSize          文件大小（字节）
 * @param status            PENDING / PROCESSING / READY / FAILED
 * @param chunkCount        切分出的片段数，READY 前为 0
 * @param charCount         正文字符数
 * @param attempts          已失败次数，达到 3 次后状态变为 FAILED
 * @param errorMessage      最近一次失败原因
 * @param createdAt         上传时间
 * @param indexedAt         最近一次解析成功的时间，从未成功为 null
 * @param citeCount         被回答引用的累计次数
 * @param negCount          引用它的回答被点踩的次数，与 citeCount 一起算差评率
 * @param tenantId          所属企业；AI 服务重新切片时据此取这家企业的向量模型
 * @param progress          解析进度，只在排队 / 解析中且 AI 服务上报过时有值，否则为 null
 * @param needsPassword     PDF 设置了打开密码、还没有提供或提供的不对（据失败原因判断），前端据此在重新解析时要求填写密码
 */
public record DocumentSummaryDto(
        String id,
        String knowledgeBaseId,
        String knowledgeBaseName,
        String ownerId,
        String title,
        String fileName,
        String fileType,
        long fileSize,
        String status,
        int securityLevel,
        int chunkCount,
        int charCount,
        int attempts,
        String errorMessage,
        LocalDateTime createdAt,
        LocalDateTime indexedAt,
        int citeCount,
        int negCount,
        int versionNo,
        String versionGroupId,
        LocalDateTime expireAt,
        String tenantId,
        ParseProgressDto progress,
        boolean needsPassword) {
}
