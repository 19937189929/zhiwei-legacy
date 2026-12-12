package com.zhiwei.agent.common.mq;

/**
 * 知识库删除事件，知识服务 -> 对话服务。
 * <p>
 * 会话在创建时绑定知识库（chat_conversation.kb_id），知识库删除后这些会话再提问已经没有检索范围，
 * 对话服务收到事件后把它们标记为 ARCHIVED（只读，保留历史），并给用户发一条站内信。
 *
 * @param tenantId        知识库所属租户（消费者在系统上下文中按它写通知）
 * @param knowledgeBaseId 被删除的知识库 ID
 * @param ownerId         知识库所有者 ID，用于给他发通知
 * @param name            知识库名称，写进通知文案
 */
public record KnowledgeBaseDeletedEvent(Long tenantId, String knowledgeBaseId, String ownerId, String name) {
}
