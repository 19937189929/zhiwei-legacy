package com.zhiwei.agent.admin.service;

import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.context.UserContext;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.admin.dto.DashboardView;
import com.zhiwei.agent.api.dto.ChatStatsDto;
import com.zhiwei.agent.api.dto.KnowledgeStatsDto;
import com.zhiwei.agent.api.dto.UserStatsDto;
import com.zhiwei.agent.api.feign.ChatInternalClient;
import com.zhiwei.agent.api.feign.KnowledgeInternalClient;
import com.zhiwei.agent.api.feign.UserInternalClient;
import com.zhiwei.agent.api.support.Results;
import com.zhiwei.agent.common.redis.RedisKeys;
import com.zhiwei.agent.common.redis.cache.CacheClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 看板聚合。
 * <p>
 * 三个上游并行查询，单个上游超时（3 秒）或调用失败时用零值兜底，并在 warnings 中说明不可用项。
 * 后台首页宁可展示部分数据，也不该因为某个服务抖动而整页 500。
 * <p>
 * 结果在 Redis 缓存 30 秒：看板是"多管理员反复刷新"的页面，聚合本身要并发调三个服务，
 * 30 秒的窗口足以把重复刷新挡在缓存层，又不会让运营看到明显过期的数字。
 * 缓存里也包含 warnings，某个服务短暂抖动后的提示会在 30 秒内保持稳定，不会忽有忽无。
 */
@Service
public class DashboardService {

    private static final Logger log = LoggerFactory.getLogger(DashboardService.class);

    /** 单个上游的等待上限。三个上游并行，整个接口最长约等于这个时间。 */
    private static final long UPSTREAM_TIMEOUT_SECONDS = 3;
    /** 对话曲线的天数。 */
    private static final int CHAT_SERIES_DAYS = 14;
    /** 看板缓存时间。 */
    private static final Duration CACHE_TTL = Duration.ofSeconds(30);

    private static final UserStatsDto EMPTY_USER_STATS = new UserStatsDto(0, 0, 0);
    private static final KnowledgeStatsDto EMPTY_KNOWLEDGE_STATS = new KnowledgeStatsDto(0, 0, 0, 0, 0);
    private static final ChatStatsDto EMPTY_CHAT_STATS = new ChatStatsDto(0, 0, 0, 0, 0, 0, List.of());

    private final UserInternalClient userClient;
    private final KnowledgeInternalClient knowledgeClient;
    private final ChatInternalClient chatClient;
    private final ThreadPoolExecutor dashboardExecutor;
    /** 看板结果缓存，Redis 不可用时 CacheClient 会直接回源。 */
    private final CacheClient cache;

    public DashboardService(UserInternalClient userClient,
                            KnowledgeInternalClient knowledgeClient,
                            ChatInternalClient chatClient,
                            ThreadPoolExecutor dashboardExecutor,
                            CacheClient cache) {
        this.userClient = userClient;
        this.knowledgeClient = knowledgeClient;
        this.chatClient = chatClient;
        this.dashboardExecutor = dashboardExecutor;
        this.cache = cache;
    }

    /** 带缓存的看板入口。 */
    public DashboardView load() {
        // 每个企业看自己的看板：缓存 key 带租户，否则 A 企业的管理员会看到 B 企业缓存的数字
        return cache.getOrLoad(RedisKeys.adminDashboard(TenantContext.require()), DashboardView.class, CACHE_TTL,
                this::aggregate);
    }

    /** 并行加载三个服务的统计并组装看板。 */
    private DashboardView aggregate() {
        // 兜底回调运行在线程池线程上，三个回调可能同时写，所以用线程安全的列表
        List<String> warnings = new CopyOnWriteArrayList<>();

        CompletableFuture<UserStatsDto> users = fetch(
                () -> Results.call(userClient::stats), EMPTY_USER_STATS, "zhiwei-user", warnings);
        CompletableFuture<KnowledgeStatsDto> knowledge = fetch(
                () -> Results.call(knowledgeClient::stats), EMPTY_KNOWLEDGE_STATS, "zhiwei-knowledge", warnings);
        CompletableFuture<ChatStatsDto> chat = fetch(
                () -> Results.call(() -> chatClient.stats(CHAT_SERIES_DAYS)), EMPTY_CHAT_STATS, "zhiwei-chat", warnings);

        // 三个 future 都已处理超时和异常，join 不会抛异常
        UserStatsDto userStats = users.join();
        KnowledgeStatsDto knowledgeStats = knowledge.join();
        ChatStatsDto chatStats = chat.join();

        return new DashboardView(
                userStats.totalUsers(),
                userStats.newUsers7d(),
                userStats.activeUsers30d(),
                knowledgeStats.knowledgeBases(),
                knowledgeStats.documents(),
                knowledgeStats.readyDocuments(),
                knowledgeStats.failedDocuments(),
                knowledgeStats.chunks(),
                chatStats.totalConversations(),
                chatStats.totalMessages(),
                chatStats.tokensIn(),
                chatStats.tokensOut(),
                chatStats.negativeFeedback(),
                chatStats.avgLatencyMs(),
                chatStats.series(),
                List.copyOf(warnings));
    }

    /**
     * 在看板线程池中异步调用一个上游，超时或失败时返回兜底值并记录告警。
     * <p>
     * orTimeout 到期后以 TimeoutException 结束 future，与调用异常走同一个 exceptionally 分支，
     * 两种情况都会出现在 warnings 里。后台线程中的 Feign 调用不会被中断，会执行到 Feign 自己的读超时。
     *
     * @param upstream 上游服务名（与 Nacos 注册名一致），写进告警文案，前端"服务状态"面板按它匹配降级的服务
     */
    private <T> CompletableFuture<T> fetch(Supplier<T> call, T fallback, String upstream, List<String> warnings) {
        return CompletableFuture.supplyAsync(withMdc(call), dashboardExecutor)
                .orTimeout(UPSTREAM_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .exceptionally(e -> {
                    log.warn("dashboard: {} unavailable", upstream, e);
                    warnings.add(upstream + " 暂不可用，相关指标以 0 占位");
                    return fallback;
                });
    }

    /**
     * 把当前线程的 MDC（含 requestId）、登录用户与租户带到线程池线程里：
     * 否则异步线程里的日志没有 requestId，InternalFeignConfig 也无法把 requestId、用户、租户透传给下游——
     * 少了租户头，下游的统计就会变成全平台的数字。
     */
    private static <T> Supplier<T> withMdc(Supplier<T> call) {
        Map<String, String> context = MDC.getCopyOfContextMap();
        LoginUser user = UserContext.get();
        Long tenantId = TenantContext.get();
        return () -> {
            Map<String, String> previous = MDC.getCopyOfContextMap();
            if (context != null) {
                MDC.setContextMap(context);
            }
            UserContext.set(user);
            TenantContext.set(tenantId);
            try {
                return call.get();
            } finally {
                UserContext.clear();
                TenantContext.clear();
                if (previous != null) {
                    MDC.setContextMap(previous);
                } else {
                    MDC.clear();
                }
            }
        };
    }
}
