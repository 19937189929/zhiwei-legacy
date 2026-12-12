package com.zhiwei.agent.common.mq;

import java.util.List;

/**
 * 回答引用事件，对话服务 -> 知识服务。
 * <p>
 * 这是"对话质量反哺知识库"的数据通路：
 * <ul>
 *   <li>HIT：一条回答成功生成且引用了文档，每篇被引用的文档"被引用次数" +1、当日热度 +1；</li>
 *   <li>NEGATIVE：用户给这条回答点了踩，它引用的文档"差评次数" +1；</li>
 *   <li>NEGATIVE_REVOKED：用户把踩改成了赞，撤销之前那次 +1。</li>
 * </ul>
 * 知识服务据此在运营后台给出"差评率高的文档"，提示运营去修订原文。
 * <p>
 * 消息可能被重复投递，消费端用 eventId 做幂等（Redis SETNX），同一个事件只累计一次。
 *
 * @param tenantId       租户 ID；热度榜按租户分开统计
 * @param eventId        事件唯一 ID（UUID），幂等键
 * @param type           HIT / NEGATIVE / NEGATIVE_REVOKED
 * @param messageId      助手消息 ID
 * @param conversationId 会话 ID
 * @param userId         提问用户 ID
 * @param documentIds    本条回答引用的文档 ID，已去重
 * @param occurredAt     事件发生时间，epoch 毫秒；热度按这个时间归入对应日期
 */
public record CitationEvent(
        Long tenantId,
        String eventId,
        String type,
        String messageId,
        String conversationId,
        String userId,
        List<String> documentIds,
        long occurredAt) {

    /** 回答引用了文档。 */
    public static final String HIT = "HIT";
    /** 回答被点踩。 */
    public static final String NEGATIVE = "NEGATIVE";
    /** 撤销点踩（改成点赞）。 */
    public static final String NEGATIVE_REVOKED = "NEGATIVE_REVOKED";
}
