package com.zhiwei.agent.chat.dto;

import java.util.List;

/**
 * 发给 Python Agent 的请求体。字段名与 ai-service/app/schemas/chat.py 一一对应。
 * 检索条数、工具步数、模型参数不在这里：它们是运营后台下发给 Python 的运行时配置（agent_config），只有一个来源。
 *
 * @param conversationId  会话 ID，Python 只用于日志
 * @param messageId       已插入的助手消息 ID，Python 在 done 事件里原样带回
 * @param userId          当前用户 ID，用量查询工具只查这个用户
 * @param tenantId        当前用户所属租户；Python 回调 Java 内部接口时放进 X-Tenant-Id，工具查询因此限定在本企业
 * @param knowledgeBaseId 会话绑定的知识库；为 null 表示没有绑定
 * @param question        本轮问题，已去掉首尾空白，最多 2000 字
 * @param mode            回答模式 QA / ANALYZE / REPORT
 * @param history         本轮之前的历史消息，按时间正序，最多 20 条，不含失败消息
 * @param excludedDocumentIds 当前用户在检索范围内看不到 / 不能用于回答的文档（高密级、未就绪、已过期），Python 检索时必须排除
 * @param knowledgeBaseIds 本轮检索的知识库：绑定时只有那一个，未绑定时是他可读的全部知识库；为空表示不检索
 */
public record AgentStreamRequest(
        String conversationId,
        String messageId,
        String userId,
        String tenantId,
        String knowledgeBaseId,
        String question,
        String mode,
        List<HistoryMessage> history,
        List<String> excludedDocumentIds,
        List<String> knowledgeBaseIds) {

    /**
     * 一条历史消息。
     *
     * @param role    小写的 user / assistant，与 OpenAI messages 格式一致
     * @param content 消息正文
     */
    public record HistoryMessage(String role, String content) {
    }
}
