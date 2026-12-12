package com.zhiwei.agent.api.dto;

/**
 * 知识域统计，全部为全量计数（不含已删除）。
 *
 * @param knowledgeBases  知识库数
 * @param documents       文档数
 * @param readyDocuments  READY 状态的文档数
 * @param failedDocuments FAILED 状态的文档数
 * @param chunks          所有文档 chunk_count 之和
 */
public record KnowledgeStatsDto(
        long knowledgeBases,
        long documents,
        long readyDocuments,
        long failedDocuments,
        long chunks) {
}
