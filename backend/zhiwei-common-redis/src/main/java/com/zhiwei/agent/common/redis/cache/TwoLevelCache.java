package com.zhiwei.agent.common.redis.cache;

import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 两级缓存：L1 进程内 Caffeine → L2 Redis（{@link CacheClient}）→ 数据源。
 * <p>
 * <b>为什么要 L1</b>：热点 key（例如被几千个会话绑定的同一个知识库摘要）每次请求都走一次 Redis 网络往返，
 * 高峰期 Redis 单 key 的 QPS 会成为瓶颈（热 key 问题）。L1 把它挡在进程内，读取是纳秒级的哈希表访问。
 * <p>
 * <b>为什么 L1 只缓存几秒</b>：多实例之间的 L1 互相不可见，存在短暂不一致。这里用两道保险：
 * <ol>
 *   <li>主动失效：任何实例 {@link #evict} 时，除了删本地和 Redis，还在 Redis 频道
 *       {@code zw:cache:evict} 广播 key，其他实例收到后删除自己的 L1（发布 / 订阅）；</li>
 *   <li>被动兜底：L1 默认只存 5 秒，即使广播丢失（Pub/Sub 不保证送达），不一致窗口也只有几秒。</li>
 * </ol>
 * <b>并发合并（single-flight）</b>：Caffeine 的 {@code get(key, loader)} 保证同一 key 在本进程内只有一个线程执行 loader，
 * 其他线程阻塞等待同一个结果——1000 个并发请求同一个过期 key，只会产生 1 次 L2 / 数据库查询。
 * L2 层的 {@link CacheClient} 再用分布式锁做跨实例的合并，两层叠加防击穿。
 * <p>
 * 空值同样缓存在 L1（用 Optional.empty 占位），配合 L2 的空值标记防穿透。
 */
public class TwoLevelCache implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(TwoLevelCache.class);
    /** 跨实例失效通知频道。 */
    public static final String EVICT_CHANNEL = "zw:cache:evict";

    private final Cache<String, Optional<Object>> local;
    private final CacheClient remote;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    /** 本实例标识，收到自己发出的失效消息时跳过（本地已经删过了）。 */
    private final String instanceId = UUID.randomUUID().toString();

    /**
     * @param localTtl     L1 存活时间，建议远小于 L2
     * @param localMaxSize L1 最大条目数，超出后按 W-TinyLFU 淘汰（比 LRU 更抗扫描型流量）
     */
    public TwoLevelCache(CacheClient remote, StringRedisTemplate redis, ObjectMapper objectMapper,
                         Duration localTtl, long localMaxSize) {
        this.remote = remote;
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.local = Caffeine.newBuilder()
                .expireAfterWrite(localTtl)
                .maximumSize(localMaxSize)
                .recordStats()
                .build();
    }

    /**
     * 读取：L1 → L2 → loader。
     *
     * @param key      缓存 key（L1 与 L2 共用）
     * @param type     值类型
     * @param remoteTtl L2 过期时间
     * @param loader   回源函数，返回 null 表示不存在
     */
    @SuppressWarnings("unchecked")
    public <T> T get(String key, Class<T> type, Duration remoteTtl, Supplier<T> loader) {
        Optional<Object> value = local.get(key, k ->
                Optional.ofNullable(remote.getOrLoad(k, type, remoteTtl, loader)));
        return (T) value.orElse(null);
    }

    /** 泛型版本。 */
    @SuppressWarnings("unchecked")
    public <T> T get(String key, JavaType type, Duration remoteTtl, Supplier<T> loader) {
        Optional<Object> value = local.get(key, k ->
                Optional.ofNullable(remote.getOrLoad(k, type, remoteTtl, loader)));
        return (T) value.orElse(null);
    }

    /**
     * 失效：删本地 L1、删 Redis L2、广播给其他实例。
     * 顺序是"先写数据库、再调用 evict"（Cache Aside），调用方负责保证。
     */
    public void evict(String key) {
        local.invalidate(key);
        remote.evict(key);
        try {
            redis.convertAndSend(EVICT_CHANNEL, instanceId + "|" + key);
        } catch (Exception e) {
            // 广播失败只影响其他实例的 L1，最多不一致 localTtl 秒
            log.warn("publish cache evict failed key={}", key, e);
        }
    }

    /** 收到其他实例的失效广播：只删本地 L1（L2 已由发起方删除）。 */
    @Override
    public void onMessage(Message message, byte[] pattern) {
        String body = new String(message.getBody(), StandardCharsets.UTF_8);
        int sep = body.indexOf('|');
        if (sep <= 0) {
            return;
        }
        if (instanceId.equals(body.substring(0, sep))) {
            return;
        }
        local.invalidate(body.substring(sep + 1));
    }

    /** L1 命中率等统计，暴露给监控或排查用。 */
    public CacheStats stats() {
        return local.stats();
    }

    /** 当前 L1 条目数（近似值）。 */
    public long localSize() {
        return local.estimatedSize();
    }

    /** 对象映射器，供需要构造泛型 JavaType 的调用方使用。 */
    public ObjectMapper objectMapper() {
        return objectMapper;
    }
}
