package com.zhiwei.agent.common.mq;

/**
 * 文档解析任务，Java -> Python。
 * <p>
 * 不把文件内容放进消息体：RabbitMQ 适合传"指令"，大文件应走对象存储或内部下载接口。
 * Python 收到后按 documentId 回源下载，既能重试，也不会把队列内存打满。
 *
 * @param documentId      kb_document.id，Python 用它回源下载文件、回调解析结果
 * @param knowledgeBaseId 所属知识库 ID，决定索引写到哪个知识库下
 * @param ownerId         文档所有者 ID，Python 目前不使用，仅随消息透传
 * @param fileName        原始文件名，仅用于日志和通知文案
 * @param fileType        扩展名（pdf、docx、md、txt 等），Python 据此选择解析器
 * @param attempt 第几次尝试，从 0 开始；由 Java 控制自动重试次数
 * @param requestId       上传请求的请求 ID，Python 写进日志，便于跨语言排查
 * @param tenantId        文档所属企业，Python 据此取这家企业接入的向量模型（每家企业的模型服务不同）
 */
public record IngestTaskEvent(
        String documentId,
        String knowledgeBaseId,
        String ownerId,
        String fileName,
        String fileType,
        int attempt,
        String requestId,
        String tenantId) {
}
