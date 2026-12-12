package com.zhiwei.agent.common.concurrent;

import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.context.UserContext;
import com.zhiwei.agent.common.jwt.LoginUser;
import org.slf4j.MDC;
import org.springframework.core.task.TaskDecorator;

import java.util.Map;

/**
 * 把请求线程的 MDC、用户上下文与租户上下文复制到业务线程池。
 * 租户丢失的后果比用户丢失更严重：异步线程里的 SQL 不再带 tenant_id 条件，会变成跨租户查询。
 * <p>
 * 没有它，异步日志里会丢失 requestId，异步任务也拿不到当前用户，是最常见的一类线上问题。
 * 任务结束后显式恢复/清理，防止线程复用导致上下文串号。
 * <p>
 * Spring 的 ThreadPoolTaskExecutor 通过 setTaskDecorator 挂载；原生 ThreadPoolExecutor 需在提交前手动调用 decorate。
 */
public class MdcTaskDecorator implements TaskDecorator {

    /**
     * 在提交任务的线程上捕获上下文，返回一个在执行线程上还原上下文的包装任务。
     *
     * @param runnable 原始任务
     * @return 包装后的任务；执行结束后执行线程的 UserContext 一定被清空，MDC 恢复到执行前状态
     */
    @Override
    public Runnable decorate(Runnable runnable) {
        // 这两行在提交线程执行；下面 lambda 里的代码在线程池线程执行
        Map<String, String> mdc = MDC.getCopyOfContextMap();
        LoginUser user = UserContext.get();
        Long tenantId = TenantContext.get();
        return () -> {
            // CallerRunsPolicy 下任务可能就在提交线程里执行，先记下原 MDC，结束后还原而不是直接清空
            Map<String, String> previous = MDC.getCopyOfContextMap();
            if (mdc != null) {
                MDC.setContextMap(mdc);
            }
            if (user != null) {
                UserContext.set(user);
            }
            TenantContext.set(tenantId);
            try {
                runnable.run();
            } finally {
                UserContext.clear();
                TenantContext.clear();
                if (previous == null) {
                    MDC.clear();
                } else {
                    MDC.setContextMap(previous);
                }
            }
        };
    }
}
