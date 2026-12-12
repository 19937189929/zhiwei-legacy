package com.zhiwei.agent.knowledge.domain;

import com.zhiwei.agent.common.exception.BizException;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

/**
 * 修订任务状态。每个状态自己声明能流转到哪些状态，流转规则只有这一处：
 * <pre>
 *   OPEN ──开始──> IN_PROGRESS ──完成──> DONE
 *     │                │
 *     ├──完成 / 关闭───┴──关闭──> CLOSED
 * </pre>
 * DONE、CLOSED 是终态，不能再变（否则已完成的任务会被重新打开）。
 */
public enum TaskStatus {

    OPEN {
        @Override
        Set<TaskStatus> allowedNext() {
            return EnumSet.of(IN_PROGRESS, DONE, CLOSED);
        }
    },
    IN_PROGRESS {
        @Override
        Set<TaskStatus> allowedNext() {
            return EnumSet.of(DONE, CLOSED);
        }
    },
    DONE {
        @Override
        Set<TaskStatus> allowedNext() {
            return EnumSet.noneOf(TaskStatus.class);
        }
    },
    CLOSED {
        @Override
        Set<TaskStatus> allowedNext() {
            return EnumSet.noneOf(TaskStatus.class);
        }
    };

    abstract Set<TaskStatus> allowedNext();

    /** 未完成（待处理或处理中）：计入"待处理"、参与超期判断、可以被自动完成或关闭。 */
    public boolean isActive() {
        return !allowedNext().isEmpty();
    }

    public boolean canTransitionTo(TaskStatus target) {
        return allowedNext().contains(target);
    }

    public void requireTransitionTo(TaskStatus target) {
        if (!canTransitionTo(target)) {
            throw BizException.badRequest("任务状态不能从 " + this + " 变为 " + target);
        }
    }

    /** 当前所有未完成状态，用于查询条件。 */
    public static Set<TaskStatus> activeStatuses() {
        EnumSet<TaskStatus> active = EnumSet.noneOf(TaskStatus.class);
        for (TaskStatus status : values()) {
            if (status.isActive()) {
                active.add(status);
            }
        }
        return active;
    }

    public static TaskStatus parse(String value) {
        try {
            return valueOf(value.strip().toUpperCase(Locale.ROOT));
        } catch (RuntimeException e) {
            throw BizException.badRequest("任务状态只能是 OPEN / IN_PROGRESS / DONE / CLOSED");
        }
    }
}
