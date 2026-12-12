package com.zhiwei.agent.admin.service;

import com.zhiwei.agent.common.context.TenantContext;
import org.junit.jupiter.api.BeforeEach;
import com.zhiwei.agent.admin.dto.DashboardView;
import com.zhiwei.agent.api.dto.ChatStatsDto;
import com.zhiwei.agent.api.dto.KnowledgeStatsDto;
import com.zhiwei.agent.api.dto.UserStatsDto;
import com.zhiwei.agent.api.feign.ChatInternalClient;
import com.zhiwei.agent.api.feign.KnowledgeInternalClient;
import com.zhiwei.agent.api.feign.UserInternalClient;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.concurrent.ThreadPools;
import com.zhiwei.agent.common.redis.cache.CacheClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DashboardServiceTest {

    private final UserInternalClient userClient = mock(UserInternalClient.class);
    private final KnowledgeInternalClient knowledgeClient = mock(KnowledgeInternalClient.class);
    private final ChatInternalClient chatClient = mock(ChatInternalClient.class);
    private final ThreadPoolExecutor executor = ThreadPools.fixed("dashboard-test", 4, 10);
    /** 缓存用直通实现：测试只关心聚合逻辑，不关心 Redis。 */
    private final CacheClient cache = mock(CacheClient.class);
    private final DashboardService service =
            new DashboardService(userClient, knowledgeClient, chatClient, executor, cache);

    DashboardServiceTest() {
        // 让缓存的 getOrLoad 直接执行 loader，模拟"未命中 -> 回源"
        when(cache.getOrLoad(anyString(), any(Class.class), any(), any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            Supplier<Object> loader = (Supplier<Object>) invocation.getArgument(3);
            return loader.get();
        });
    }

    @BeforeEach
    void enterTenant() {
        TenantContext.set(2L);
    }

    @AfterEach
    void shutdown() {
        TenantContext.clear();
        executor.shutdownNow();
    }

    @Test
    void failedUpstreamFallsBackToZeroAndIsReportedByServiceName() {
        when(userClient.stats()).thenReturn(ApiResult.ok(new UserStatsDto(10, 2, 5)));
        when(knowledgeClient.stats()).thenThrow(new IllegalStateException("knowledge down"));
        when(chatClient.stats(anyInt())).thenReturn(ApiResult.ok(new ChatStatsDto(3, 4, 5, 6, 1, 800, List.of())));

        DashboardView view = service.load();

        assertThat(view.totalUsers()).isEqualTo(10);
        assertThat(view.documents()).isZero();
        assertThat(view.totalConversations()).isEqualTo(3);
        assertThat(view.warnings()).singleElement().asString().contains("zhiwei-knowledge");
    }

    @Test
    void tenantContextReachesPoolThreadsAndCacheKeyIsPerTenant() {
        // 三个上游调用在看板线程池里执行：必须带着租户，否则 Feign 不会透传 X-Tenant-Id，统计会变成全平台
        List<Long> seenTenants = new java.util.concurrent.CopyOnWriteArrayList<>();
        when(userClient.stats()).thenAnswer(inv -> {
            seenTenants.add(TenantContext.get());
            return ApiResult.ok(new UserStatsDto(1, 1, 1));
        });
        when(knowledgeClient.stats()).thenAnswer(inv -> {
            seenTenants.add(TenantContext.get());
            return ApiResult.ok(new KnowledgeStatsDto(1, 2, 1, 1, 9));
        });
        when(chatClient.stats(anyInt())).thenReturn(ApiResult.ok(new ChatStatsDto(1, 1, 1, 1, 0, 1, List.of())));

        service.load();

        assertThat(seenTenants).containsExactlyInAnyOrder(2L, 2L);
        verify(cache).getOrLoad(eq("zw:admin:dashboard:2"), any(Class.class), any(), any());
    }

    @Test
    void allUpstreamsHealthyMeansNoWarnings() {
        when(userClient.stats()).thenReturn(ApiResult.ok(new UserStatsDto(1, 1, 1)));
        when(knowledgeClient.stats()).thenReturn(ApiResult.ok(new KnowledgeStatsDto(1, 2, 1, 1, 9)));
        when(chatClient.stats(anyInt())).thenReturn(ApiResult.ok(new ChatStatsDto(1, 1, 1, 1, 0, 1, List.of())));

        assertThat(service.load().warnings()).isEmpty();
    }
}
