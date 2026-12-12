package com.zhiwei.agent.api.dto;

import java.time.LocalDateTime;

/**
 * 文档引用质量行，运营后台"知识质量"面板使用。
 * <p>
 * 数据来自两条链路：对话服务发出的引用事件在 Redis 累加，定时任务批量刷入 kb_document；
 * 运营据此判断哪些文档"被频繁引用但用户不满意"，安排修订原文。
 *
 * @param documentId        文档 ID
 * @param knowledgeBaseId   所属知识库 ID
 * @param knowledgeBaseName 知识库名称，已删除时为空串
 * @param title             文档标题
 * @param citeCount         被回答引用的总次数
 * @param negCount          引用它的回答被点踩的次数
 * @param negativeRate      差评率 = negCount / citeCount，百分比保留两位小数
 * @param lastCitedAt       最近一次被引用的时间
 */
public record QualityRow(
        String documentId,
        String knowledgeBaseId,
        String knowledgeBaseName,
        String title,
        int citeCount,
        int negCount,
        double negativeRate,
        LocalDateTime lastCitedAt) {
}
