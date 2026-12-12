package com.zhiwei.agent.chat.service;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import com.zhiwei.agent.chat.bridge.ChatEventPublisher;
import com.zhiwei.agent.chat.dto.Citation;
import com.zhiwei.agent.chat.entity.ChatMessage;
import com.zhiwei.agent.chat.mapper.ChatMessageMapper;
import com.zhiwei.agent.common.mq.KnowledgeGapEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/**
 * 把一轮回答的最终结果落库并记账。
 * <p>
 * 回答内容、用量统计、额度结算事件、引用 / 缺口 / 审计事件在同一个事务里：
 * 回答存下来了，账就一定会记（结算事件随事务提交进入事务消息表，由账号服务按消息 ID 去重记账）；
 * 任何一步失败整体回滚，不会出现"回答已保存、用量没记"或"用量记了两次"。
 * <p>
 * 回写按 STREAMING 状态做 CAS：消息在生成期间被删除、或已被 {@link StaleStreamSweeper} 判定为中断，
 * 都不会被覆盖，也不会记账。
 */
@Component
public class AnswerRecorder {

    private static final Logger log = LoggerFactory.getLogger(AnswerRecorder.class);

    /** 事务里实际发生了什么：是否写入了消息、是否发出了结算事件（发出了，预占就交给结算消费，不能再释放）。 */
    private record Recorded(boolean written, boolean settling) {
        static final Recorded NOTHING = new Recorded(false, false);
    }

    private final ChatMessageMapper messageMapper;
    private final TransactionTemplate transactionTemplate;
    private final UsageService usageService;
    private final ChatEventPublisher events;
    private final ChatQuotaGateway quota;
    private final ObjectMapper objectMapper;

    public AnswerRecorder(ChatMessageMapper messageMapper, TransactionTemplate transactionTemplate,
                          UsageService usageService, ChatEventPublisher events, ChatQuotaGateway quota,
                          ObjectMapper objectMapper) {
        this.messageMapper = messageMapper;
        this.transactionTemplate = transactionTemplate;
        this.usageService = usageService;
        this.events = events;
        this.quota = quota;
        this.objectMapper = objectMapper;
    }

    /**
     * 失败的回答也保存已生成的部分内容，便于用户看到中断前的结果、便于排查；但失败或空回答不计用量、不扣额度。
     *
     * @return 是否写入成功；false 表示消息已不在生成中（被删除或已被判定中断），本轮什么都没记
     */
    public boolean record(StreamSession session, AnswerOutcome outcome) {
        ChatMessage update = toMessage(session, outcome);
        Recorded recorded = Recorded.NOTHING;
        try {
            recorded = transactionTemplate.execute(tx -> {
                if (messageMapper.completeStreaming(update) == 0) {
                    return Recorded.NOTHING;
                }
                if (!outcome.succeeded()) {
                    return new Recorded(true, false);
                }
                StreamSession.Usage usage = session.usage();
                usageService.record(session.user().id(), usage.tokensIn(), usage.tokensOut());
                boolean settling = usage.totalTokens() > 0;
                if (settling) {
                    events.quotaSettle(session.user().tenantId(), session.user().id(), session.reservationId(),
                            session.messageId(), usage.totalTokens());
                }
                publishAnswerEvents(session);
                return new Recorded(true, settling);
            });
            if (recorded == null) {
                recorded = Recorded.NOTHING;
            }
            return recorded.written();
        } finally {
            // 没有发出结算事件的预占都立即释放：失败、空回答、没有用量、消息已不在生成中、写库异常回滚。
            // 原来只在"失败"分支释放，成功但没收到 usage 时预占要等 2 分钟过期才归还
            if (!recorded.settling()) {
                quota.release(session.user().id(), session.reservationId());
            }
        }
    }

    private ChatMessage toMessage(StreamSession session, AnswerOutcome outcome) {
        StreamSession.Usage usage = session.usage();
        ChatMessage message = new ChatMessage();
        message.setId(session.messageId());
        message.setContent(session.content());
        message.setStatus(outcome.status().name());
        message.setErrorMessage(outcome.error());
        message.setTokensIn(usage.tokensIn());
        message.setTokensOut(usage.tokensOut());
        message.setLatencyMs(usage.latencyMs());
        message.setModel(usage.model());
        message.setToolAnswered(usage.toolAnswered());
        message.setCitations(serialize(session.messageId(), session.citations()));
        return message;
    }

    private String serialize(Long messageId, List<Citation> citations) {
        if (citations.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(citations);
        } catch (JacksonException e) {
            log.warn("serialize citations failed message={}", messageId, e);
            return null;
        }
    }

    /** 回答成功后的业务事件（与保存回答同一个事务，经事务消息表投递）。 */
    private void publishAnswerEvents(StreamSession session) {
        if (session.isKnowledgeGap()) {
            events.knowledgeGap(session.conversation().getKbId(), session.question(), KnowledgeGapEvent.NO_HIT);
        }
        // 只在成功分支里累计引用：失败或空回答不能把文档算成"被引用了"
        List<String> documentIds = session.citedDocumentIds();
        if (documentIds.isEmpty()) {
            return;
        }
        String conversationId = String.valueOf(session.conversation().getId());
        events.citationHit(String.valueOf(session.messageId()), conversationId, session.user().id(), documentIds);
        List<String> confidential = session.restrictions().confidentialAmong(documentIds);
        if (!confidential.isEmpty()) {
            events.auditConfidentialCitation(session.user().tenantId(), session.user().id(), session.user().nickname(),
                    conversationId, confidential);
        }
    }
}
