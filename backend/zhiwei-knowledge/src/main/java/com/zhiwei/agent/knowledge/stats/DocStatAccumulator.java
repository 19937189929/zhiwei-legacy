package com.zhiwei.agent.knowledge.stats;

import java.util.Map;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import com.zhiwei.agent.api.dto.HotDocumentDto;
import com.zhiwei.agent.common.redis.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.concurrent.TimeUnit;

/**
 * 文档质量指标的 Redis 累加器。
 * <p>
 * 为什么不直接 UPDATE MySQL：一条热门回答被引用 6 篇文档，如果每篇都同步更新，
 * 一次对话结束就要打 6 次写库；高峰期这些分散的 UPDATE 会与业务查询争抢 InnoDB 行锁。
 * 这里改成"先写 Redis（内存操作），每 30 秒批量刷一次库"，把 N 次随机写聚合成一次批量写，
 * 代价是短暂的延迟——运营看板晚半分钟看到数字，完全可以接受。
 * <p>
 * 数据结构：
 * <ul>
 *   <li>{@code doc:stat:delta}（HASH）：{@code {docId}:cite} 与 {@code {docId}:neg} 两个计数器，
 *       HINCRBY 原子累加，负数用于撤销；</li>
 *   <li>{@code doc:stat:last-cited}（HASH）：docId -> 最近引用时间的毫秒值，刷库时取最大值；</li>
 *   <li>{@code doc:hot:yyyyMMdd}（ZSET）：docId -> 当天被引用次数，供"近 7 天热门文档"排行；
 *       保留 8 天后自动删除，避免 Redis 无限增长。</li>
 * </ul>
 * 更新流程：消费者收到事件 -> 幂等去重 -> 累加 Redis。刷库由 {@link DocStatFlushJob} 完成。
 */
@Component
public class DocStatAccumulator {

    private static final Logger log = LoggerFactory.getLogger(DocStatAccumulator.class);
    /** 热度榜保留天数：多留一天，保证"近 7 天"在跨天时不会缺数据。 */
    private static final int HOT_RETENTION_DAYS = 8;

    private final StringRedisTemplate redis;
    private final DefaultRedisScript<Long> moveFieldsScript = script("lua/stat_move_fields.lua");
    private final DefaultRedisScript<Long> compareDeleteScript = script("lua/hash_compare_delete.lua");

    public DocStatAccumulator(StringRedisTemplate redis) {
        this.redis = redis;
    }

    private static DefaultRedisScript<Long> script(String path) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setLocation(new org.springframework.core.io.ClassPathResource(path));
        script.setResultType(Long.class);
        return script;
    }

    /**
     * 累计一次引用 / 差评。
     *
     * @param documentId 文档 ID
     * @param citeDelta  被引用次数增量（命中 +1，撤销 -1）
     * @param negDelta   差评次数增量（点踩 +1，撤销 -1）
     * @param occurredAt 事件发生时间，决定热度归入哪一天
     */
    public void accumulate(Long tenantId, String documentId, int citeDelta, int negDelta, long occurredAt) {
        if (documentId == null || documentId.isBlank() || (citeDelta == 0 && negDelta == 0)) {
            return;
        }
        try {
            String deltaKey = RedisKeys.docStatDelta();
            if (citeDelta != 0) {
                redis.opsForHash().increment(deltaKey, documentId + ":cite", citeDelta);
            }
            if (negDelta != 0) {
                redis.opsForHash().increment(deltaKey, documentId + ":neg", negDelta);
            }
            // 热度榜按租户分开：每家企业只看到自己的热门文档；旧版本消息没有租户时只累计计数
            if (citeDelta > 0 && tenantId != null) {
                // 只有正向引用才刷新"最近被引用时间"和热度榜，撤销不应该把文档重新推上热门
                redis.opsForHash().put(RedisKeys.docLastCited(), documentId, String.valueOf(occurredAt));
                LocalDate day = java.time.Instant.ofEpochMilli(occurredAt)
                        .atZone(ZoneId.systemDefault()).toLocalDate();
                String hotKey = RedisKeys.docHot(tenantId, day);
                redis.opsForZSet().incrementScore(hotKey, documentId, citeDelta);
                // 每天的第一个事件设置过期时间；已有 TTL 时 EXPIRE 会覆盖成同样的值，幂等
                redis.expire(hotKey, Duration.ofDays(HOT_RETENTION_DAYS));
            }
        } catch (Exception e) {
            // Redis 不可用只丢统计，不影响主流程；这里不抛出，避免消费者重试
            log.warn("accumulate doc stats failed doc={}", documentId, e);
        }
    }

    /**
     * 取出并删除全部增量，供刷库任务使用。
     * <p>
     * 用 RENAME 把当前 HASH 换成一个临时 key，再读取临时 key：
     * 这样"读取"与"清空"之间到达的新事件会写进新的 {@code doc:stat:delta}，不会丢失。
     *
     * @return 临时 key；没有增量时返回 null
     */
    public String rotateDelta() {
        String deltaKey = RedisKeys.docStatDelta();
        String rotating = deltaKey + ":flushing";
        try {
            Boolean exists = redis.hasKey(deltaKey);
            if (!Boolean.TRUE.equals(exists)) {
                // 主 key 没有新增量，但上一轮刷库失败留下了临时 key：直接刷它。
                // 原来这里返回 null，遗留的统计要等到下一次有新事件才会被处理
                return Boolean.TRUE.equals(redis.hasKey(rotating)) ? rotating : null;
            }
            // 上一次刷库失败留下的数据先合并回来，避免被覆盖
            if (Boolean.TRUE.equals(redis.hasKey(rotating))) {
                merge(rotating, deltaKey);
            }
            redis.rename(deltaKey, rotating);
            return rotating;
        } catch (Exception e) {
            log.warn("rotate doc stat delta failed", e);
            return null;
        }
    }

    /** 把若干字段从临时 key 原子地挪回主 key（超出本轮批量上限的部分，留给下一轮）。 */
    public void deferFields(String rotatingKey, java.util.Collection<String> fields) {
        if (fields.isEmpty()) {
            return;
        }
        redis.execute(moveFieldsScript, java.util.List.of(rotatingKey, RedisKeys.docStatDelta()), fields.toArray());
    }

    /**
     * 删除已经写入数据库的"最近引用时间"：只删值没变过的字段。
     * 刷库期间同一文档又被引用、写入了更新的时间戳，就保留它，交给下一轮。
     */
    public void clearLastCited(Map<Object, Object> written) {
        if (written.isEmpty()) {
            return;
        }
        Object[] args = new Object[written.size() * 2];
        int i = 0;
        for (var entry : written.entrySet()) {
            args[i++] = String.valueOf(entry.getKey());
            args[i++] = String.valueOf(entry.getValue());
        }
        try {
            redis.execute(compareDeleteScript, java.util.List.of(RedisKeys.docLastCited()), args);
        } catch (Exception e) {
            // 删不掉只是让下一轮再写一次同样的时间戳（只前进不后退），不影响正确性
            log.warn("clear last-cited timestamps failed", e);
        }
    }

    /** 刷库成功后清理临时 key。 */
    public void clear(String rotatingKey) {
        try {
            redis.delete(rotatingKey);
        } catch (Exception e) {
            log.warn("clear doc stat delta failed key={}", rotatingKey, e);
        }
    }

    /** 把刷库失败的数据合并回主 key，下一轮再试。 */
    public void rollback(String rotatingKey) {
        try {
            merge(rotatingKey, RedisKeys.docStatDelta());
        } catch (Exception e) {
            log.warn("rollback doc stat delta failed key={}", rotatingKey, e);
        }
    }

    /**
     * 最近 days 天的热门文档，按引用次数倒序。
     * <p>
     * 多天用 ZUNIONSTORE 合并到一个临时 key（缓存 60 秒），再取前 limit；
     * 只查 1 天时直接读当天的 ZSET，避免对空集合做 ZUNIONSTORE。
     * Redis 不可用时返回空列表——热门榜是展示型数据，不值得让接口报错。
     */
    public java.util.List<HotDocumentDto> hotDocuments(Long tenantId, int days, int limit) {
        LocalDate today = LocalDate.now();
        try {
            if (days <= 1) {
                return toDtos(redis.opsForZSet().reverseRangeWithScores(RedisKeys.docHot(tenantId, today), 0, limit - 1L));
            }
            String[] keys = new String[days];
            for (int i = 0; i < days; i++) {
                keys[i] = RedisKeys.docHot(tenantId, today.minusDays(i));
            }
            String unionKey = RedisKeys.docHotUnion(tenantId, days);
            redis.opsForZSet().unionAndStore(keys[0], java.util.Arrays.asList(keys).subList(1, keys.length), unionKey);
            redis.expire(unionKey, Duration.ofSeconds(60));
            return toDtos(redis.opsForZSet().reverseRangeWithScores(unionKey, 0, Math.max(0, limit - 1L)));
        } catch (Exception e) {
            log.warn("query hot documents failed", e);
            return java.util.List.of();
        }
    }

    /** ZSET 结果转 DTO。 */
    private static java.util.List<HotDocumentDto> toDtos(
            java.util.Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> tuples) {
        if (tuples == null) {
            return java.util.List.of();
        }
        return tuples.stream()
                .map(tuple -> new HotDocumentDto(tuple.getValue(), "",
                        tuple.getScore() == null ? 0 : tuple.getScore().longValue()))
                .toList();
    }

    /** 把 source 里所有计数字段累加到 target，然后删除 source。 */
    private void merge(String source, String target) {
        var entries = redis.opsForHash().entries(source);
        entries.forEach((field, value) -> {
            try {
                redis.opsForHash().increment(target, field, Long.parseLong(String.valueOf(value)));
            } catch (NumberFormatException ignored) {
                // 脏数据直接跳过，不让一个字段阻塞整批
            }
        });
        redis.delete(source);
    }
}
