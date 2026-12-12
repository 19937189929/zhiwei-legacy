package com.zhiwei.agent.knowledge.stats;

import com.zhiwei.agent.common.redis.RedisKeys;
import java.util.List;
import java.util.ArrayList;
import org.springframework.transaction.support.TransactionTemplate;
import com.zhiwei.agent.knowledge.mapper.KbDocumentMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;

/**
 * 文档质量指标刷库任务：每 30 秒把 Redis 里的增量批量写回 kb_document。
 * <p>
 * 一次刷库的步骤：
 * <ol>
 *   <li>RENAME 出增量 HASH（读写分离，见 {@link DocStatAccumulator#rotateDelta()}）；</li>
 *   <li>按文档合并 cite / neg 两个计数器；</li>
 *   <li>在一个事务里逐条 UPDATE，失败则把整批合并回主 key，下一轮重试。</li>
 * </ol>
 * 多实例部署时用 Redis 分布式锁保证同一时刻只有一个实例在刷：
 * 两个实例同时刷会把同一份增量写两遍，计数直接翻倍。
 */
@Component
public class DocStatFlushJob {

    private static final Logger log = LoggerFactory.getLogger(DocStatFlushJob.class);
    /** 单次刷库最多处理的文档数，防止积压后一次事务过大。 */
    private static final int BATCH_LIMIT = 500;

    private final DocStatAccumulator accumulator;
    private final KbDocumentMapper documentMapper;
    private final StringRedisTemplate redis;
    private final com.zhiwei.agent.common.redis.lock.DistributedLock lock;
    private final TransactionTemplate transactionTemplate;

    public DocStatFlushJob(DocStatAccumulator accumulator, KbDocumentMapper documentMapper,
                           StringRedisTemplate redis,
                           com.zhiwei.agent.common.redis.lock.DistributedLock lock,
                           TransactionTemplate transactionTemplate) {
        this.transactionTemplate = transactionTemplate;
        this.accumulator = accumulator;
        this.documentMapper = documentMapper;
        this.redis = redis;
        this.lock = lock;
    }

    /**
     * 每 30 秒执行一次。cron 的秒字段用 7/37，避开整分钟时其他定时任务的峰值。
     * 不会堆积：Spring 在本轮执行完才计算下一个触发时间，刷库变慢时只会跳过触发点，不会并发再起一轮。
     */
    @Scheduled(cron = "7,37 * * * * *")
    public void flush() {
        // 锁 TTL 30 秒：刷库正常在 1 秒内完成；拿不到锁说明别的实例正在刷，直接跳过
        var handle = lock.tryLock("doc-stat-flush", java.time.Duration.ofSeconds(30));
        if (handle.isEmpty()) {
            return;
        }
        try (var ignored = handle.get()) {
            flushLocked();
        }
    }

    /**
     * 刷库主流程，已持有分布式锁。
     * <p>
     * 一致性要点：
     * <ul>
     *   <li>超出 {@link #BATCH_LIMIT} 的文档先原子地挪回主 key，临时 key 里只剩本轮要写的这一批；
     *       原来超出部分会随临时 key 一起被删掉，统计永久丢失；</li>
     *   <li>这一批的 UPDATE 在一个数据库事务里（编程式事务：本方法由同类的 flush() 调用，
     *       {@code @Transactional} 注解在自调用时不生效，原来实际上每条 UPDATE 各自提交，
     *       中途失败后把整批合并回去，已提交的那几篇在下一轮被重复计数）；</li>
     *   <li>事务失败时没有任何文档被更新，把整批合并回主 key 重试，不会重复计数。</li>
     * </ul>
     */
    void flushLocked() {
        String rotating = accumulator.rotateDelta();
        if (rotating == null) {
            return;
        }
        Map<String, long[]> deltas = new HashMap<>();
        Map<String, List<String>> fieldsByDocument = new HashMap<>();
        Map<Object, Object> written = new HashMap<>();
        try {
            var entries = redis.opsForHash().entries(rotating);
            for (var entry : entries.entrySet()) {
                String field = String.valueOf(entry.getKey());
                int sep = field.lastIndexOf(':');
                if (sep <= 0) {
                    continue;
                }
                String documentId = field.substring(0, sep);
                String kind = field.substring(sep + 1);
                long value;
                try {
                    value = Long.parseLong(String.valueOf(entry.getValue()));
                } catch (NumberFormatException e) {
                    continue;
                }
                long[] slot = deltas.computeIfAbsent(documentId, k -> new long[2]);
                if ("cite".equals(kind)) {
                    slot[0] += value;
                } else if ("neg".equals(kind)) {
                    slot[1] += value;
                }
                fieldsByDocument.computeIfAbsent(documentId, k -> new ArrayList<>()).add(field);
            }
            List<String> documents = new ArrayList<>(deltas.keySet());
            if (documents.size() > BATCH_LIMIT) {
                List<String> deferred = new ArrayList<>();
                documents.subList(BATCH_LIMIT, documents.size()).forEach(id -> deferred.addAll(fieldsByDocument.get(id)));
                accumulator.deferFields(rotating, deferred);
                documents = documents.subList(0, BATCH_LIMIT);
            }

            Map<Object, Object> lastCited = redis.opsForHash().entries(RedisKeys.docLastCited());
            List<String> batch = documents;
            transactionTemplate.executeWithoutResult(status -> {
                for (String id : batch) {
                    long[] delta = deltas.get(id);
                    Object cited = lastCited.get(id);
                    documentMapper.addQualityStats(Long.valueOf(id), clampToInt(delta[0]), clampToInt(delta[1]),
                            parseMillis(cited));
                    if (cited != null) {
                        written.put(id, cited);
                    }
                }
            });
        } catch (Exception e) {
            // 事务已整体回滚：把整批合并回主 key，下一轮重试；记录日志便于发现持续失败
            log.error("flush doc quality stats failed, will retry", e);
            accumulator.rollback(rotating);
            return;
        }
        // 已提交：清理临时 key。这一步失败的话下一轮会把这批再合并回来、重复计入，只能记错误日志人工核对
        accumulator.clear(rotating);
        accumulator.clearLastCited(written);
        if (!deltas.isEmpty()) {
            log.info("flushed doc quality stats: {} documents", Math.min(deltas.size(), BATCH_LIMIT));
        }
    }

    private static int clampToInt(long value) {
        return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, value));
    }

    /** 毫秒时间戳转本地时间；字段缺失或非法时返回 null（表示不更新 last_cited_at）。 */
    private static LocalDateTime parseMillis(Object raw) {
        if (raw == null) {
            return null;
        }
        try {
            return LocalDateTime.ofInstant(Instant.ofEpochMilli(Long.parseLong(String.valueOf(raw))), ZoneId.systemDefault());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
