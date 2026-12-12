package com.zhiwei.agent.knowledge.search;

import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.redis.lock.DistributedLock;
import com.zhiwei.agent.knowledge.mapper.KbDocumentMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 全文索引对账：清理 ES 里已删除 / 已被取代 / 数据库里不存在的文档的残留索引。
 * <p>
 * 删除链路正常时用不上它：删除与取代在同一个事务里写删除事件，提交后先尽力删一次，
 * 再由 {@code IndexCleanupConsumer} 按 30 秒间隔重试约 10 分钟。仍会漏掉的情况：ES 停机超过重试窗口、
 * 删除事件在消费失败队列里没人重放、人工改库、解析回调与删除竞态（回调先判断"未删除"、删除提交、回调再写 ES）。
 * 残留的后果是已删除文档的标题和摘要继续出现在全文搜索结果里。
 * <p>
 * 规则与向量库对账（ai-service {@code IndexReconciler} + {@code POST /internal/knowledge/documents/live}）一致：
 * <ul>
 *   <li>只把"已删除""已被取代""不存在"判为失效——它们是终态，判定之后不会再变回在用，晚一点删也不会误删；</li>
 *   <li>解析失败、排队中、解析中都不算失效：用户可以重试，重试成功写入的索引不能被这里删掉；</li>
 *   <li>按页判断：先拿到这一页在数据库里的结论，再删这一页；ES 或 MySQL 任何一步抛异常，整轮立即终止，
 *       绝不把"查询失败"当成"文档不存在"。已经处理过的页结论是对的，不需要回滚；</li>
 *   <li>跨租户执行（{@link TenantContext#ignore}）：索引里混着所有企业的文档，带着租户条件查会把别的企业的
 *       在用文档误判为不存在。</li>
 * </ul>
 * 多实例部署时用分布式锁保证同一时刻只有一个实例在跑：重复执行虽然无害（删除幂等），但会把 ES 和 MySQL 的
 * 扫描压力翻倍。锁的 TTL 30 分钟，远大于一轮的正常耗时（每页一次 scroll + 一条 IN 查询）；超时后另一个实例可能并发再跑一轮，
 * 后果也只是重复删除。
 */
@Component
public class SearchIndexReconciler {

    private static final Logger log = LoggerFactory.getLogger(SearchIndexReconciler.class);
    static final String LOCK = "search-index:reconcile";
    static final Duration LOCK_TTL = Duration.ofMinutes(30);
    /** 每页文档数：与 selectLiveIds 的 IN 列表上限、向量库对账的批大小一致。 */
    static final int PAGE_SIZE = 1000;

    private final DocumentSearchService searchService;
    private final KbDocumentMapper documentMapper;
    private final DistributedLock lock;
    private final Counter removedCounter;

    public SearchIndexReconciler(DocumentSearchService searchService, KbDocumentMapper documentMapper,
                                 DistributedLock lock, MeterRegistry meterRegistry) {
        this.searchService = searchService;
        this.documentMapper = documentMapper;
        this.lock = lock;
        this.removedCounter = Counter.builder("zhiwei.search.reconcile.removed")
                .description("全文索引对账清理掉的残留文档数")
                .register(meterRegistry);
    }

    /** 每小时一次，分钟错开其他整点任务（修订任务扫描在 23 分）。 */
    @Scheduled(cron = "${agent.knowledge.index-reconcile-cron:0 47 * * * *}")
    public void scheduled() {
        try {
            reconcile();
        } catch (Exception e) {
            // ES / MySQL 暂时不可用：这一轮放弃，下一轮再来；不影响搜索与问答
            log.error("search index reconcile failed, will retry next round", e);
        }
    }

    /**
     * 执行一轮对账（定时任务与内部接口共用）。
     *
     * @return 结果；别的实例正在对账时返回 {@link ReconcileResult#skipped()}
     * @throws RuntimeException ES 或 MySQL 不可用，本轮已终止
     */
    public ReconcileResult reconcile() {
        Optional<DistributedLock.Handle> handle = lock.tryLock(LOCK, LOCK_TTL);
        if (handle.isEmpty()) {
            log.info("search index reconcile skipped, another instance is running");
            return ReconcileResult.skippedResult();
        }
        try (DistributedLock.Handle ignored = handle.get()) {
            return reconcileLocked();
        }
    }

    ReconcileResult reconcileLocked() {
        long start = System.currentTimeMillis();
        AtomicLong removed = new AtomicLong();
        long checked = searchService.scanIds(PAGE_SIZE, page -> removed.addAndGet(cleanPage(page)));
        if (removed.get() > 0) {
            // 删除默认约 1 秒后才对 scroll 可见，不刷新的话紧接着再对账会把同一批条目重复删除、重复计数
            searchService.refresh();
        }
        long elapsed = System.currentTimeMillis() - start;
        if (removed.get() > 0) {
            log.warn("search index reconcile removed {} stale documents of {} in {}ms", removed.get(), checked, elapsed);
        } else {
            log.info("search index reconcile ok, {} documents checked in {}ms", checked, elapsed);
        }
        return new ReconcileResult(false, checked, removed.get(), elapsed);
    }

    /** 处理一页：查出其中仍在用的文档，其余逐个删除。任何异常向上抛，终止整轮。 */
    int cleanPage(List<String> ids) {
        List<Long> numeric = new ArrayList<>(ids.size());
        for (String id : ids) {
            Long parsed = parseId(id);
            if (parsed == null) {
                // 不是本系统写入的条目（_id 都是 kb_document.id）：不认识的数据不动，留给人工判断
                log.warn("search index has a non-document entry, skipped: {}", id);
            } else {
                numeric.add(parsed);
            }
        }
        if (numeric.isEmpty()) {
            return 0;
        }
        Set<Long> live = new HashSet<>(TenantContext.ignore(() -> documentMapper.selectLiveIds(numeric)));
        int removed = 0;
        for (Long id : numeric) {
            if (!live.contains(id)) {
                searchService.delete(id);
                removed++;
                removedCounter.increment();
                log.info("search index reconcile removed stale document {}", id);
            }
        }
        return removed;
    }

    private static Long parseId(String id) {
        if (id == null || !id.matches("\\d{1,19}")) {
            return null;
        }
        try {
            return Long.valueOf(id);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 一轮对账的结果。
     *
     * @param skipped   别的实例正在对账，本次没有执行
     * @param checked   扫描的索引条目数
     * @param removed   删除的残留条目数
     * @param elapsedMs 耗时，单位毫秒
     */
    public record ReconcileResult(boolean skipped, long checked, long removed, long elapsedMs) {

        static ReconcileResult skippedResult() {
            return new ReconcileResult(true, 0, 0, 0);
        }
    }
}
