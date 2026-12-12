package com.zhiwei.agent.api.dto;

/**
 * 检索命中。snippet 由 ES 高亮返回，可能含 em 标签，由前端按纯文本渲染。
 *
 * @param documentId      文档 ID
 * @param knowledgeBaseId 所属知识库 ID
 * @param title           文档标题
 * @param snippet         命中片段，没有高亮结果时取正文开头
 * @param score           ES 的 BM25 相关度分数，没有固定上限，只用于排序
 */
public record DocumentHitDto(
        String documentId,
        String knowledgeBaseId,
        String title,
        String snippet,
        double score) {
}
