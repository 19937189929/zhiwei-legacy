package com.zhiwei.agent.api.dto;

/**
 * 知识库摘要。对话服务在创建会话前用它校验归属。
 *
 * @param id            知识库 ID
 * @param name          名称
 * @param ownerId       所有者 ID，字符串形式
 * @param documentCount 文档数
 * @param readyDocuments 已解析完成、可检索的文档数；为 0 时前端提示"该知识库暂无可检索文档"
 */
public record KnowledgeBaseSummaryDto(
        String id,
        String name,
        String ownerId,
        long documentCount,
        long readyDocuments) {
}
