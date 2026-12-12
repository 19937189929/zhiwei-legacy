package com.zhiwei.agent.chat.bridge;

import com.zhiwei.agent.common.mq.QuotaSettleEvent;
import com.zhiwei.agent.common.mq.KnowledgeGapEvent;
import com.zhiwei.agent.common.mq.OperationLogEvent;
import com.zhiwei.agent.common.outbox.OutboxPublisher;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.enums.NoticeType;
import com.zhiwei.agent.common.mq.CitationEvent;
import com.zhiwei.agent.common.mq.MqConstants;
import com.zhiwei.agent.common.mq.NoticeEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 对话域的消息出口：引用质量事件与站内信。
 * <p>
 * 引用质量事件是"对话反哺知识库"的起点：一条回答引用了哪些文档、这条回答用户是否满意，
 * 只有对话服务知道；把它发到 MQ 后，知识服务异步累计到文档指标，运营后台据此发现低质量原文。
 * 两条链路都使用"发送失败只记日志"的策略：统计与通知不是关键路径，
 * 不能因为 MQ 抖动让已经生成好的回答失败。
 */
@Component
public class ChatEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(ChatEventPublisher.class);

    private final OutboxPublisher outbox;

    public ChatEventPublisher(OutboxPublisher outbox) {
        this.outbox = outbox;
    }

    /**
     * 回答成功生成且引用了文档，累计"被引用次数"。
     *
     * @param messageId      助手消息 ID
     * @param conversationId 会话 ID
     * @param userId         提问用户 ID
     * @param documentIds    引用文档 ID（去重后），为空时不发送
     */
    public void citationHit(String messageId, String conversationId, Long userId, List<String> documentIds) {
        publish(CitationEvent.HIT, messageId, conversationId, userId, documentIds);
    }

    /**
     * 额度结算：与保存回答在同一个事务里写入事务消息表，账号服务按助手消息 ID 去重记账（恰好一次）。
     * 原来是对话结束时同步调用账号服务，失败只记一行日志——账号服务抖一下，这次对话的 Token 就永远不会计入。
     */
    public void quotaSettle(Long tenantId, Long userId, String reservationId, Long messageId, long tokens) {
        outbox.publish(MqConstants.EXCHANGE, MqConstants.RK_QUOTA_SETTLE, new QuotaSettleEvent(
                tenantId, String.valueOf(userId), reservationId, String.valueOf(messageId), tokens,
                System.currentTimeMillis()));
    }

    /** 用户点踩，引用到的文档差评次数 +1。 */
    public void citationNegative(String messageId, String conversationId, Long userId, List<String> documentIds) {
        publish(CitationEvent.NEGATIVE, messageId, conversationId, userId, documentIds);
    }

    /** 用户把踩改成赞，撤销之前的差评。 */
    public void citationNegativeRevoked(String messageId, String conversationId, Long userId, List<String> documentIds) {
        publish(CitationEvent.NEGATIVE_REVOKED, messageId, conversationId, userId, documentIds);
    }

    /** 给用户发站内信（由账号服务消费落库）。 */
    public void notify(Long userId, NoticeType type, String title, String content) {
        outbox.publish(MqConstants.EXCHANGE, MqConstants.RK_NOTICE,
                NoticeEvent.toUser(TenantContext.get(), String.valueOf(userId), type.name(), title, content));
    }

    /**
     * 回答引用了机密文档：写一条审计（谁、在哪个会话、引用了哪些机密文档）。
     * 用户本身有权看这些文档，审计不是拦截，而是留痕——企业对 AI 接触机密资料最常提的要求就是"可追溯"。
     */
    public void auditConfidentialCitation(Long tenantId, Long userId, String userName, String conversationId,
                                          List<String> documentIds) {
        outbox.publish(MqConstants.EXCHANGE, MqConstants.RK_OPERATION_LOG, new OperationLogEvent(
                tenantId, userId, userName, "回答引用机密文档", "conversation:" + conversationId,
                "引用的机密文档：" + String.join(",", documentIds), "", Instant.now().toEpochMilli()));
    }

    /** 知识缺口：绑定了知识库的会话里，问题没有检索到可引用的内容，或无引用的回答被点踩。 */
    public void knowledgeGap(Long kbId, String question, String reason) {
        if (kbId == null || question == null || question.isBlank()) {
            return;
        }
        outbox.publish(MqConstants.EXCHANGE, MqConstants.RK_KNOWLEDGE_GAP, new KnowledgeGapEvent(
                TenantContext.get(), String.valueOf(kbId), question, reason, Instant.now().toEpochMilli()));
    }

    private void publish(String type, String messageId, String conversationId, Long userId, List<String> documentIds) {
        if (documentIds == null || documentIds.isEmpty()) {
            return;
        }
        outbox.publish(MqConstants.EXCHANGE, MqConstants.RK_CITATION,
                new CitationEvent(TenantContext.get(), UUID.randomUUID().toString(), type, messageId, conversationId,
                        String.valueOf(userId), List.copyOf(documentIds), Instant.now().toEpochMilli()));
    }
}
