package com.zhiwei.agent.common.mq;

/**
 * 文档删除事件，Java -> Python。
 * 向量索引不存在事务，文档删除后必须异步通知 Python 清理，否则会出现"已删除文档仍被引用"。
 *
 * @param documentId      被删除的文档 ID（kb_document.id）
 * @param knowledgeBaseId 文档所属知识库 ID，Python 按知识库分目录存放索引，用它定位
 */
public record DocumentDeletedEvent(String documentId, String knowledgeBaseId) {
}
