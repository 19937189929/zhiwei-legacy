package com.zhiwei.agent.chat.service;

import tools.jackson.databind.ObjectMapper;
import com.zhiwei.agent.chat.bridge.ChatEventPublisher;
import com.zhiwei.agent.chat.dto.Citation;
import com.zhiwei.agent.chat.entity.ChatMessage;
import com.zhiwei.agent.chat.entity.Conversation;
import com.zhiwei.agent.chat.mapper.ChatMessageMapper;
import com.zhiwei.agent.common.enums.MessageStatus;
import com.zhiwei.agent.common.jwt.LoginUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 单轮对话的状态规则与收尾记账：结果一致、资源恰好归还一次、预占不泄漏。 */
class StreamSessionTest {

    private static final LoginUser USER = new LoginUser(7L, 2L, "u", "用户", null);

    private final ChatMessageMapper messageMapper = mock(ChatMessageMapper.class);
    private final TransactionTemplate tx = mock(TransactionTemplate.class);
    private final UsageService usageService = mock(UsageService.class);
    private final ChatEventPublisher events = mock(ChatEventPublisher.class);
    private final ChatQuotaGateway quota = mock(ChatQuotaGateway.class);
    private final AnswerRecorder recorder = new AnswerRecorder(messageMapper, tx, usageService, events, quota,
            new ObjectMapper());

    @BeforeEach
    @SuppressWarnings("unchecked")
    void runCallbacksInline() {
        when(tx.execute(any())).thenAnswer(inv -> ((TransactionCallback<Object>) inv.getArgument(0)).doInTransaction(null));
    }

    private static StreamSession session(Long kbId, Restrictions restrictions) {
        Conversation conversation = new Conversation();
        conversation.setId(100L);
        conversation.setKbId(kbId);
        return new StreamSession(USER, conversation, 200L, "年假怎么算", restrictions, "rsv-1",
                new SseEmitter(), null);
    }

    // ------------------------------------------------------------------ 结果

    @Test
    void successWithoutAnyTextBecomesFailureWithAReason() {
        AnswerOutcome outcome = AnswerOutcome.of(MessageStatus.DONE, null, "  ");
        assertThat(outcome.succeeded()).isFalse();
        assertThat(outcome.error()).isEqualTo(AnswerOutcome.EMPTY_ANSWER);
        assertThat(AnswerOutcome.of(MessageStatus.FAILED, null, "部分内容").error()).isEqualTo("生成失败");
        assertThat(AnswerOutcome.of(MessageStatus.DONE, "ignored", "答案").succeeded()).isTrue();
    }

    // ------------------------------------------------------------------ 状态

    @Test
    void finishIsGrantedExactlyOnceAndLateDeltasAreDropped() {
        StreamSession s = session(null, Restrictions.NONE);
        s.appendDelta("你好");
        assertThat(s.tryFinish()).isTrue();
        assertThat(s.tryFinish()).isFalse();
        s.appendDelta("，迟到的片段");
        assertThat(s.content()).isEqualTo("你好");
    }

    @Test
    void upstreamAttachedAfterFinishIsCancelledImmediately() {
        StreamSession s = session(null, Restrictions.NONE);
        s.tryFinish();
        Disposable subscription = mock(Disposable.class);
        s.attachUpstream(subscription);
        verify(subscription).dispose();
    }

    @Test
    void excludedCitationsAreDroppedAndConfidentialOnesAudited() {
        Restrictions r = new Restrictions(true, List.of("9"), Set.of("secret"), Set.of("conf"));
        StreamSession s = session(9L, r);
        List<Citation> kept = s.replaceCitations(List.of(
                new Citation("secret", "t", "x", 0.9), new Citation("conf", "t", "x", 0.8),
                new Citation("pub", "t", "x", 0.7), new Citation("pub", "t", "y", 0.6)));
        assertThat(kept).extracting(Citation::documentId).containsExactly("conf", "pub", "pub");
        assertThat(s.citedDocumentIds()).containsExactly("conf", "pub");
        assertThat(r.confidentialAmong(s.citedDocumentIds())).containsExactly("conf");
        assertThat(s.isKnowledgeGap()).isFalse();
    }

    @Test
    void knowledgeGapOnlyWhenTheKnowledgeBaseWasActuallySearched() {
        assertThat(session(9L, Restrictions.NONE).isKnowledgeGap()).isTrue();
        assertThat(session(9L, Restrictions.KB_UNAVAILABLE).isKnowledgeGap()).isFalse();
        assertThat(session(null, Restrictions.NONE).isKnowledgeGap()).isFalse();
        // 额度、用量这类问题由数据类工具回答，没有引用是正常的，不是知识库缺资料
        StreamSession byTool = session(9L, Restrictions.NONE);
        byTool.recordUsage(new StreamSession.Usage(100, 50, 1200, "m", true));
        assertThat(byTool.isKnowledgeGap()).isFalse();
        assertThat(Restrictions.KB_UNAVAILABLE.knowledgeBaseIdFor(session(9L, Restrictions.NONE).conversation()))
                .isNull();
    }

    // ------------------------------------------------------------------ 记账

    @Test
    void successfulAnswerSettlesAndKeepsTheReservationForTheSettlement() {
        StreamSession s = session(9L, Restrictions.NONE);
        s.appendDelta("答案");
        s.recordUsage(new StreamSession.Usage(100, 50, 1200, "m"));
        when(messageMapper.completeStreaming(any())).thenReturn(1);

        assertThat(recorder.record(s, AnswerOutcome.of(MessageStatus.DONE, null, s.content()))).isTrue();

        ArgumentCaptor<ChatMessage> written = ArgumentCaptor.forClass(ChatMessage.class);
        verify(messageMapper).completeStreaming(written.capture());
        assertThat(written.getValue().getStatus()).isEqualTo("DONE");
        assertThat(written.getValue().getErrorMessage()).isNull();
        verify(usageService).record(7L, 100, 50);
        verify(events).quotaSettle(2L, 7L, "rsv-1", 200L, 150L);
        verify(events).knowledgeGap(9L, "年假怎么算", "NO_HIT");
        verify(quota, never()).release(any(), any());
    }

    @Test
    void successWithoutUsageReleasesTheReservationInsteadOfWaitingForExpiry() {
        StreamSession s = session(null, Restrictions.NONE);
        s.appendDelta("答案");
        when(messageMapper.completeStreaming(any())).thenReturn(1);

        recorder.record(s, AnswerOutcome.of(MessageStatus.DONE, null, s.content()));

        verify(events, never()).quotaSettle(any(), any(), any(), any(), anyLong());
        verify(quota).release(7L, "rsv-1");
    }

    @Test
    void failedAnswerKeepsPartialContentButRecordsNothing() {
        StreamSession s = session(null, Restrictions.NONE);
        s.appendDelta("一半");
        s.recordUsage(new StreamSession.Usage(100, 50, 1200, "m"));
        when(messageMapper.completeStreaming(any())).thenReturn(1);

        recorder.record(s, AnswerOutcome.of(MessageStatus.FAILED, "客户端已断开", s.content()));

        ArgumentCaptor<ChatMessage> written = ArgumentCaptor.forClass(ChatMessage.class);
        verify(messageMapper).completeStreaming(written.capture());
        assertThat(written.getValue().getContent()).isEqualTo("一半");
        assertThat(written.getValue().getErrorMessage()).isEqualTo("客户端已断开");
        verify(usageService, never()).record(any(), anyLong(), anyLong());
        verify(quota).release(7L, "rsv-1");
    }

    @Test
    void messageNoLongerStreamingIsNotOverwrittenNorBilled() {
        StreamSession s = session(null, Restrictions.NONE);
        s.appendDelta("答案");
        s.recordUsage(new StreamSession.Usage(100, 50, 1200, "m"));
        when(messageMapper.completeStreaming(any())).thenReturn(0);

        assertThat(recorder.record(s, AnswerOutcome.of(MessageStatus.DONE, null, s.content()))).isFalse();

        verify(usageService, never()).record(any(), anyLong(), anyLong());
        verify(events, never()).quotaSettle(any(), any(), any(), any(), anyLong());
        verify(quota, times(1)).release(7L, "rsv-1");
    }

    @Test
    void reservationIsReleasedWhenTheTransactionRollsBack() {
        StreamSession s = session(null, Restrictions.NONE);
        s.appendDelta("答案");
        s.recordUsage(new StreamSession.Usage(100, 50, 1200, "m"));
        when(messageMapper.completeStreaming(any())).thenReturn(1);
        org.mockito.Mockito.doThrow(new IllegalStateException("db down")).when(usageService)
                .record(any(), anyLong(), anyLong());

        assertThatThrownBy(() -> recorder.record(s, AnswerOutcome.of(MessageStatus.DONE, null, s.content())))
                .isInstanceOf(IllegalStateException.class);
        verify(quota).release(7L, "rsv-1");
    }
}
