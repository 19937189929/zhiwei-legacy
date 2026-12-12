package com.zhiwei.agent.knowledge.stats;

import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.knowledge.entity.KnowledgeBase;
import com.zhiwei.agent.knowledge.entity.KbDocument;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.common.concurrent.ThreadPools;
import com.zhiwei.agent.common.redis.bloom.RedisBloomFilter;
import com.zhiwei.agent.common.redis.lock.DistributedLock;
import com.zhiwei.agent.knowledge.mapper.KbDocumentMapper;
import com.zhiwei.agent.knowledge.mapper.KnowledgeBaseMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 知识域的两个布隆过滤器：知识库 ID、文档 ID。
 * <p>
 * 用在"按 ID 读取"的热点入口前面：
 * <ul>
 *   <li>{@code /internal/knowledge/bases/{id}}——对话服务每次新建会话都调用；</li>
 *   <li>用户下载、预签名、重试、删除文档时按 ID 读取。</li>
 * </ul>
 * 一次请求的完整防护顺序是：<b>布隆过滤器 → 本地 Caffeine → Redis → MySQL</b>，
 * 布隆过滤器判定"一定不存在"的随机 ID 直接 404，连缓存都不访问。
 * <p>
 * 构建与维护：
 * <ol>
 *   <li>启动后异步构建（{@link CompletableFuture} + 独立线程池），不拖慢应用启动；位图已存在则跳过；</li>
 *   <li>新建知识库 / 上传文档时<b>先写过滤器、再落库</b>：反过来会有"已经落库但过滤器还没有"的窗口，
 *       那段时间里正常请求会被误判 404；</li>
 *   <li>每天凌晨全量重建一次（临时 key + RENAME），清掉已删除的 ID；多实例用分布式锁只让一个实例重建。</li>
 * </ol>
 */
@Component
public class KnowledgeBloomFilters {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeBloomFilters.class);

    private final RedisBloomFilter baseIds;
    private final RedisBloomFilter documentIds;
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final KbDocumentMapper documentMapper;
    private final DistributedLock lock;
    /** 构建用的单线程池：全量构建是低频的批处理，不需要并发，也不应占用业务线程。 */
    private final ThreadPoolExecutor rebuildPool = ThreadPools.fixed("bloom-rebuild", 1, 4);

    public KnowledgeBloomFilters(StringRedisTemplate redis, KnowledgeBaseMapper knowledgeBaseMapper,
                                 KbDocumentMapper documentMapper, DistributedLock lock) {
        // 知识库数量远少于文档：20 万 / 1%，约 240KB；文档 100 万 / 1%，约 1.2MB
        this.baseIds = new RedisBloomFilter(redis, "kb-ids", 200_000, 0.01);
        this.documentIds = new RedisBloomFilter(redis, "doc-ids", 1_000_000, 0.01);
        this.knowledgeBaseMapper = knowledgeBaseMapper;
        this.documentMapper = documentMapper;
        this.lock = lock;
    }

    /** 应用就绪后异步构建缺失的过滤器。 */
    @EventListener(ApplicationReadyEvent.class)
    public void buildOnStartup() {
        CompletableFuture.runAsync(() -> rebuild(false), rebuildPool)
                .exceptionally(e -> {
                    log.warn("initial bloom build failed, filters fail open until next rebuild", e);
                    return null;
                });
    }

    /** 每天 04:23 全量重建，清理已删除的 ID。 */
    @Scheduled(cron = "0 23 4 * * *")
    public void nightlyRebuild() {
        rebuild(true);
    }

    /**
     * 重建过滤器。
     *
     * @param force false 时只构建不存在的位图（启动场景）；true 时无条件重建（定时清理）
     */
    public void rebuild(boolean force) {
        var handle = lock.tryLock("bloom-rebuild:knowledge", Duration.ofMinutes(5));
        if (handle.isEmpty()) {
            return;
        }
        try (var ignored = handle.get()) {
            // 布隆过滤器覆盖全平台的 ID，查询必须显式忽略租户条件：重建也可能由某个租户的请求触发
            // （见 addBase / addDocument），线程池会传递请求上下文，不忽略的话过滤器里只剩这一家的 ID，
            // 其他企业的知识库会被全部判成"一定不存在"
            if (force || !baseIds.exists()) {
                List<String> ids = TenantContext.ignore(() -> knowledgeBaseMapper.selectObjs(
                        Wrappers.<KnowledgeBase>lambdaQuery().select(KnowledgeBase::getId))).stream()
                        .map(String::valueOf).toList();
                baseIds.rebuild(ids);
            }
            if (force || !documentIds.exists()) {
                List<String> ids = TenantContext.ignore(() -> documentMapper.selectObjs(
                        Wrappers.<KbDocument>lambdaQuery().select(KbDocument::getId))).stream()
                        .map(String::valueOf).toList();
                documentIds.rebuild(ids);
            }
        }
    }

    /** 知识库 ID 可能存在；false 表示一定不存在。 */
    public boolean mightContainBase(Long id) {
        return id != null && baseIds.mightContain(String.valueOf(id));
    }

    /** 文档 ID 可能存在；false 表示一定不存在。 */
    public boolean mightContainDocument(Long id) {
        return id != null && documentIds.mightContain(String.valueOf(id));
    }

    /** 新建知识库前登记 ID。位图缺失（Redis 被清空）时异步重建，重建前查询失败开放。 */
    public void addBase(Long id) {
        if (!baseIds.add(String.valueOf(id))) {
            rebuildAsync();
        }
    }

    /** 上传文档前登记 ID。 */
    public void addDocument(Long id) {
        if (!documentIds.add(String.valueOf(id))) {
            rebuildAsync();
        }
    }

    private void rebuildAsync() {
        log.warn("bloom filter missing, rebuilding in background");
        CompletableFuture.runAsync(() -> rebuild(false), rebuildPool)
                .exceptionally(e -> {
                    log.warn("bloom rebuild failed, filters fail open until next rebuild", e);
                    return null;
                });
    }

    @PreDestroy
    public void shutdown() {
        rebuildPool.shutdown();
    }
}
