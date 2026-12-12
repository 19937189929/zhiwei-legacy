package com.zhiwei.agent.common.redis.cache;

import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectMapper;
import com.zhiwei.agent.common.redis.lock.DistributedLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * Cache Aside 读缓存工具，处理缓存的三类经典问题：
 * <ul>
 *   <li><b>穿透</b>：查询不存在的数据（例如别人瞎猜的知识库 ID）每次都会打到数据库。
 *       回源结果为 null 时写入空值标记并缓存 60 秒，短时间内同样的请求直接返回 null；</li>
 *   <li><b>击穿</b>：热点 key 过期瞬间大量请求同时回源。用分布式锁保证只有一个线程回源重建，
 *       其他线程短暂等待后读缓存，等不到再降级直接回源；</li>
 *   <li><b>雪崩</b>：大量 key 同时过期。写入时在基础 TTL 上叠加 0~10% 的随机抖动，把过期时间打散。</li>
 * </ul>
 * 更新策略：业务写数据库后调用 {@link #evict} 删除缓存（先写库、再删缓存），下次读取时回源。
 * <p>
 * Redis 不可用时所有方法降级为直接回源，缓存只是加速手段，不能成为可用性的短板。
 */
public class CacheClient {

    private static final Logger log = LoggerFactory.getLogger(CacheClient.class);
    /** 空值标记。用一个不可能是合法 JSON 的字符串，避免与真实数据混淆。 */
    private static final String NULL_MARKER = "#null#";
    /** 空值标记的缓存时间：足以挡住短时间的重复穿透，又不会让新建的数据长时间不可见。 */
    private static final Duration NULL_TTL = Duration.ofSeconds(60);
    /** 重建锁的持有上限。 */
    private static final Duration REBUILD_LOCK_TTL = Duration.ofSeconds(5);
    /** 没拿到重建锁的线程最多等待几轮，每轮 50ms。 */
    private static final int WAIT_ROUNDS = 6;

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final DistributedLock lock;

    public CacheClient(StringRedisTemplate redis, ObjectMapper objectMapper, DistributedLock lock) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.lock = lock;
    }

    /**
     * 读缓存，未命中时回源并写入。
     *
     * @param key    缓存 key，见 RedisKeys
     * @param type   值类型
     * @param ttl    基础过期时间，实际 TTL 会叠加最多 10% 的随机值
     * @param loader 回源函数；返回 null 表示数据不存在，会缓存空值标记
     * @return 缓存值或回源结果，数据不存在时为 null
     */
    public <T> T getOrLoad(String key, Class<T> type, Duration ttl, Supplier<T> loader) {
        return getOrLoad(key, objectMapper.constructType(type), ttl, loader);
    }

    /** 泛型版本，用于 List 等带类型参数的值。 */
    public <T> T getOrLoad(String key, JavaType type, Duration ttl, Supplier<T> loader) {
        Optional<Lookup<T>> cached = read(key, type);
        if (cached.isEmpty()) {
            // Redis 不可用：直接回源
            return loader.get();
        }
        if (cached.get().hit()) {
            return cached.get().value();
        }

        // 未命中：只让一个线程回源重建，避免热点 key 过期时的击穿
        Optional<DistributedLock.Handle> handle = tryLock(key);
        if (handle.isPresent()) {
            try (DistributedLock.Handle ignored = handle.get()) {
                // 双重检查：排队拿锁期间可能已经被别人重建好了
                Optional<Lookup<T>> again = read(key, type);
                if (again.isPresent() && again.get().hit()) {
                    return again.get().value();
                }
                T value = loader.get();
                write(key, value, ttl);
                return value;
            }
        }
        for (int i = 0; i < WAIT_ROUNDS; i++) {
            sleepQuietly();
            Optional<Lookup<T>> again = read(key, type);
            if (again.isPresent() && again.get().hit()) {
                return again.get().value();
            }
        }
        // 等不到就降级直接回源：宁可多打一次数据库，也不让请求失败
        return loader.get();
    }

    /** 删除缓存。写操作提交后调用；失败只记日志，最坏情况是读到旧值直到过期。 */
    public void evict(String key) {
        try {
            redis.delete(key);
        } catch (Exception e) {
            log.warn("evict cache {} failed", key, e);
        }
    }

    /** 直接写入缓存（不经过回源），用于主动预热。 */
    public void put(String key, Object value, Duration ttl) {
        write(key, value, ttl);
    }

    /**
     * 读缓存。外层 Optional 为空表示 Redis 不可用；内层 Lookup.hit 区分命中与未命中。
     */
    private <T> Optional<Lookup<T>> read(String key, JavaType type) {
        try {
            String raw = redis.opsForValue().get(key);
            if (raw == null) {
                return Optional.of(Lookup.miss());
            }
            if (NULL_MARKER.equals(raw)) {
                return Optional.of(Lookup.hit(null));
            }
            return Optional.of(Lookup.hit(objectMapper.readValue(raw, type)));
        } catch (Exception e) {
            log.warn("read cache {} failed, fallback to loader", key, e);
            return Optional.empty();
        }
    }

    private void write(String key, Object value, Duration ttl) {
        try {
            if (value == null) {
                redis.opsForValue().set(key, NULL_MARKER, NULL_TTL);
                return;
            }
            redis.opsForValue().set(key, objectMapper.writeValueAsString(value), jitter(ttl));
        } catch (Exception e) {
            log.warn("write cache {} failed", key, e);
        }
    }

    private Optional<DistributedLock.Handle> tryLock(String key) {
        try {
            return lock.tryLock("cache:" + key, REBUILD_LOCK_TTL);
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** 基础 TTL 加 0~10% 的随机抖动，打散过期时间。 */
    private static Duration jitter(Duration ttl) {
        long millis = ttl.toMillis();
        long extra = millis <= 10 ? 0 : ThreadLocalRandom.current().nextLong(millis / 10);
        return Duration.ofMillis(millis + extra);
    }

    private static void sleepQuietly() {
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 一次缓存读取的结果。
     *
     * @param hit   是否命中（命中空值标记也算命中，value 为 null）
     * @param value 缓存值
     */
    private record Lookup<T>(boolean hit, T value) {
        static <T> Lookup<T> hit(T value) {
            return new Lookup<>(true, value);
        }

        static <T> Lookup<T> miss() {
            return new Lookup<>(false, null);
        }
    }
}
