package com.zhiwei.agent.common.mq;

/**
 * 知识缺口事件，对话服务 -> 知识服务。
 * <p>
 * 绑定了知识库的会话里，一个问题检索不到任何可引用的内容（NO_HIT），或者回答没有引用还被点了踩（NEGATIVE），
 * 说明知识库里缺这方面的资料。知识服务按"知识库 + 归一化问题指纹"聚合计数，运营据此决定补充哪些文档。
 * 经事务消息表投递；聚合是 INSERT ... ON DUPLICATE KEY 累加，重复消费会多计一次，对排序影响可以忽略。
 *
 * @param tenantId        租户
 * @param knowledgeBaseId 会话绑定的知识库
 * @param question        原始提问
 * @param reason          NO_HIT / NEGATIVE
 * @param occurredAt      发生时间，epoch 毫秒
 */
public record KnowledgeGapEvent(Long tenantId, String knowledgeBaseId, String question, String reason,
                                long occurredAt) {

    public static final String NO_HIT = "NO_HIT";
    public static final String NEGATIVE = "NEGATIVE";
}
