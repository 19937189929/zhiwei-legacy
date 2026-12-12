package com.zhiwei.agent.common.db.tx;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 把"不能回滚的外部操作"推迟到事务提交之后执行。
 * <p>
 * 事务里删除 MinIO 对象、删除 ES 索引、远程释放额度、失效缓存，都不会随数据库一起回滚：
 * 一旦事务后面的步骤失败，数据库恢复原样，外部状态却已经变了（文档还在、原文没了）。
 * 缓存在提交前失效还会被并发读用旧数据重新填回去。所以这类操作统一放到提交之后：
 * <ul>
 *   <li>有事务：注册 afterCommit 回调，回滚时不执行；</li>
 *   <li>没有事务：立即执行。</li>
 * </ul>
 * 回调里的异常只记日志，不影响已经提交的事务（外部操作本身应可重试或有兜底，例如定时清理、全量重建）。
 */
public final class AfterCommit {

    private static final Logger log = LoggerFactory.getLogger(AfterCommit.class);

    private AfterCommit() {
    }

    public static void run(String description, Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    execute(description, action);
                }
            });
            return;
        }
        execute(description, action);
    }

    private static void execute(String description, Runnable action) {
        try {
            action.run();
        } catch (Exception e) {
            log.warn("after-commit action failed: {}", description, e);
        }
    }
}
