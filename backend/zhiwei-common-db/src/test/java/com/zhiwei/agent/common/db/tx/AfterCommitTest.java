package com.zhiwei.agent.common.db.tx;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class AfterCommitTest {

    @AfterEach
    void clear() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void runsImmediatelyWithoutTransaction() {
        AtomicInteger runs = new AtomicInteger();
        AfterCommit.run("t", runs::incrementAndGet);
        assertThat(runs).hasValue(1);
    }

    @Test
    void defersUntilCommitAndSkipsOnRollback() {
        AtomicInteger runs = new AtomicInteger();
        TransactionSynchronizationManager.initSynchronization();
        AfterCommit.run("t", runs::incrementAndGet);
        assertThat(runs).as("事务提交前不执行").hasValue(0);

        // 回滚：只触发 afterCompletion，不触发 afterCommit
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
        assertThat(runs).as("回滚不执行").hasValue(0);

        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        assertThat(runs).as("提交后执行").hasValue(1);
    }

    @Test
    void failuresAfterCommitAreSwallowed() {
        TransactionSynchronizationManager.initSynchronization();
        AfterCommit.run("t", () -> {
            throw new IllegalStateException("minio down");
        });
        // 已提交的事务不应因外部清理失败而抛异常
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
    }
}
