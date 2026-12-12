package com.zhiwei.agent.api.dto;

/**
 * 近 N 天热门文档，来自知识服务 Redis 中的每日热度 ZSET 合并结果。
 *
 * @param documentId 文档 ID
 * @param title      文档标题，文档已删除时为空串
 * @param citations  窗口内被引用次数
 */
public record HotDocumentDto(String documentId, String title, long citations) {
}
