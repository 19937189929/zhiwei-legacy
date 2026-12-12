package com.zhiwei.agent.knowledge.lifecycle;

import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.knowledge.domain.TaskReason;
import com.zhiwei.agent.knowledge.domain.TaskStatus;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LifecycleRulesTest {

    @Test
    void sameQuestionWithDifferentPunctuationAndFillersSharesFingerprint() {
        String a = KnowledgeGapService.normalize("请问，公司年假怎么算？");
        String b = KnowledgeGapService.normalize("公司年假怎么算吗");
        String c = KnowledgeGapService.normalize("公司 年假 怎么算 ?");
        assertThat(a).isEqualTo("公司年假怎么算").isEqualTo(b).isEqualTo(c);
        assertThat(KnowledgeGapService.fingerprint(a)).isEqualTo(KnowledgeGapService.fingerprint(c)).hasSize(32);
        assertThat(KnowledgeGapService.normalize("公司年假怎么算"))
                .isNotEqualTo(KnowledgeGapService.normalize("公司病假怎么算"));
    }

    @Test
    void taskStateMachine() {
        assertThatCode(() -> TaskStatus.OPEN.requireTransitionTo(TaskStatus.IN_PROGRESS)).doesNotThrowAnyException();
        assertThatCode(() -> TaskStatus.IN_PROGRESS.requireTransitionTo(TaskStatus.DONE)).doesNotThrowAnyException();
        assertThatCode(() -> TaskStatus.OPEN.requireTransitionTo(TaskStatus.CLOSED)).doesNotThrowAnyException();
        // 终态不能被重新打开，处理中不能退回待处理，也不能原地"流转"
        assertThatThrownBy(() -> TaskStatus.DONE.requireTransitionTo(TaskStatus.OPEN)).isInstanceOf(BizException.class);
        assertThatThrownBy(() -> TaskStatus.CLOSED.requireTransitionTo(TaskStatus.DONE)).isInstanceOf(BizException.class);
        assertThatThrownBy(() -> TaskStatus.IN_PROGRESS.requireTransitionTo(TaskStatus.OPEN)).isInstanceOf(BizException.class);
        assertThatThrownBy(() -> TaskStatus.IN_PROGRESS.requireTransitionTo(TaskStatus.IN_PROGRESS))
                .isInstanceOf(BizException.class);
    }

    @Test
    void activeStatusesAreExactlyTheNonTerminalOnes() {
        assertThat(TaskStatus.activeStatuses()).containsExactlyInAnyOrder(TaskStatus.OPEN, TaskStatus.IN_PROGRESS);
        assertThat(TaskStatus.DONE.isActive()).isFalse();
        assertThat(TaskStatus.CLOSED.isActive()).isFalse();
    }

    @Test
    void statusParsingIsLenientOnCaseButRejectsUnknownValues() {
        assertThat(TaskStatus.parse(" in_progress ")).isEqualTo(TaskStatus.IN_PROGRESS);
        assertThatThrownBy(() -> TaskStatus.parse("ACTIVE")).isInstanceOf(BizException.class);
        assertThatThrownBy(() -> TaskStatus.parse(null)).isInstanceOf(BizException.class);
    }

    @Test
    void taskTitlesNameTheSubjectAndReason() {
        assertThat(TaskReason.NEGATIVE_FEEDBACK.titleFor("差旅制度")).contains("《差旅制度》", "差评");
        assertThat(TaskReason.EXPIRED.titleFor("员工手册")).contains("《员工手册》", "已过期");
        assertThat(TaskReason.EXPIRING.titleFor("员工手册")).contains("即将过期");
        assertThat(TaskReason.KNOWLEDGE_GAP.titleFor("年假怎么算")).isEqualTo("补充资料：年假怎么算");
    }
}
