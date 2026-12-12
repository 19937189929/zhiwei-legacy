package com.zhiwei.agent.api.config;

import com.zhiwei.agent.common.concurrent.NamedThreadFactory;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.context.UserContext;
import com.zhiwei.agent.common.enums.Role;
import com.zhiwei.agent.common.jwt.LoginUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** 熔断器线程池必须把调用方的租户 / 用户带到执行线程，并在任务结束后清理。 */
class FeignContextPropagationConfigurationTest {

    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), new NamedThreadFactory("test-cb"));
    private final FeignContextPropagationConfiguration.ContextPropagatingExecutor executor =
            new FeignContextPropagationConfiguration.ContextPropagatingExecutor(pool);

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        UserContext.clear();
        executor.shutdownNow();
    }

    @Test
    void submittedTaskSeesCallerTenantAndUser() throws Exception {
        TenantContext.set(2L);
        UserContext.set(new LoginUser(9L, 2L, "alice", "Alice", Role.USER));

        String seen = executor.submit(() -> TenantContext.get() + "/" + UserContext.get().id()).get();

        assertThat(seen).isEqualTo("2/9");
    }

    @Test
    void workerThreadIsCleanedAfterTask() throws Exception {
        TenantContext.set(2L);
        executor.submit(() -> TenantContext.get()).get();
        TenantContext.clear();

        // 同一个工作线程接着执行一个没有上下文的任务：不能读到上一个任务的租户
        Long leaked = executor.submit(TenantContext::get).get();
        assertThat(leaked).isNull();
    }
}
