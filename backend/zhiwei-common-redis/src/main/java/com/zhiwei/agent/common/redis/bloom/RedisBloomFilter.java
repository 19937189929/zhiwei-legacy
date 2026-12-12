package com.zhiwei.agent.common.redis.bloom;

import com.zhiwei.agent.common.redis.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scripting.support.ResourceScriptSource;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * 基于 Redis 位图（SETBIT / GETBIT）的布隆过滤器，用来在缓存之前挡住"根本不存在的 ID"。
 * <p>
 * <b>它解决什么问题</b>：缓存穿透。攻击者或爬虫拿随机 ID 请求 {@code /knowledge/bases/123456}，
 * 缓存必然不命中，每次都打到 MySQL。空值缓存能挡住"同一个"不存在的 ID，挡不住"每次都不一样"的随机 ID；
 * 布隆过滤器则用约 1.2MB 内存记住 100 万个合法 ID，判断"一定不存在"时直接返回 404，连缓存都不用查。
 * <p>
 * <b>参数计算</b>（标准公式）：
 * <pre>
 *   位数 m = -n·ln(p) / (ln2)²      哈希次数 k = (m / n)·ln2
 *   n = 100 万、p = 1% 时 m ≈ 958 万位（约 1.2MB），k = 7
 * </pre>
 * <b>哈希</b>：一次 MD5 取前后两个 64 位整数 h1、h2，用"双重哈希" {@code h1 + i·h2} 生成 k 个位置，
 * 等价于 k 个独立哈希函数（Kirsch–Mitzenmacher），只算一次摘要。
 * <p>
 * <b>原子性</b>：k 个位的写入 / 查询放在一个 Lua 脚本里，一次网络往返、不会读到"写了一半"的状态。
 * <p>
 * <b>局限与应对</b>：
 * <ul>
 *   <li>只能增不能删：删除的 ID 仍会被判"可能存在"，落到缓存 / 数据库再返回 404，只是少挡一次，正确性不受影响；
 *       定时用全量 ID 重建到临时 key 再 RENAME 原子替换，清掉已删除的 ID；</li>
 *   <li>有误判（约 1%）：只会"放过"不存在的 ID，绝不会"拦住"存在的 ID；</li>
 *   <li>Redis 故障或位图被清空：脚本返回"可能存在"，退化为没有过滤器，而不是拒绝所有请求。</li>
 * </ul>
 */
public class RedisBloomFilter {

    private static final Logger log = LoggerFactory.getLogger(RedisBloomFilter.class);

    private final StringRedisTemplate redis;
    private final String key;
    private final long bitSize;
    private final int hashCount;
    private final DefaultRedisScript<Long> addScript;
    private final DefaultRedisScript<Long> containsScript;

    /**
     * @param name               过滤器名，最终 key 为 {@code zw:bloom:{name}}
     * @param expectedInsertions 预计元素个数 n
     * @param falsePositiveRate  期望误判率 p，例如 0.01
     */
    public RedisBloomFilter(StringRedisTemplate redis, String name, long expectedInsertions, double falsePositiveRate) {
        this.redis = redis;
        this.key = RedisKeys.bloom(name);
        this.bitSize = optimalBits(expectedInsertions, falsePositiveRate);
        this.hashCount = optimalHashes(expectedInsertions, bitSize);
        this.addScript = script("lua/bloom_add.lua");
        this.containsScript = script("lua/bloom_contains.lua");
    }

    /**
     * 写入一个元素，调用方应在落库前写入。
     *
     * @return false 表示位图当前不存在（只记进了最近登记集合），调用方应触发一次重建；
     *         Redis 不可用时也返回 true（查询会失败开放，不需要重建）
     */
    public boolean add(String value) {
        try {
            Object[] args = new Object[hashCount + 1];
            args[0] = value;
            Object[] offsets = offsets(value);
            System.arraycopy(offsets, 0, args, 1, offsets.length);
            Long result = redis.execute(addScript, List.of(key, recentKey()), args);
            return result == null || result == 1L;
        } catch (Exception e) {
            log.warn("bloom add failed key={} value={}", key, value, e);
            return true;
        }
    }

    /** 最近登记集合：重建期间新增的元素在这里，RENAME 之后重放。 */
    String recentKey() {
        return key + ":recent";
    }

    /**
     * 是否可能存在。
     *
     * @return false 表示一定不存在（可以直接返回 404）；true 表示可能存在，需要继续查缓存 / 数据库
     */
    public boolean mightContain(String value) {
        try {
            Long result = redis.execute(containsScript, List.of(key), offsets(value));
            return result == null || result == 1L;
        } catch (Exception e) {
            // 失败开放：过滤器只是优化手段，不能因为它挂了把合法请求全部拒绝
            log.warn("bloom check failed key={}, fail open", key, e);
            return true;
        }
    }

    /** 过滤器位图是否已构建。 */
    public boolean exists() {
        try {
            return Boolean.TRUE.equals(redis.hasKey(key));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 用全量元素重建：先写入临时 key，写完再 RENAME 覆盖正式 key。
     * <p>
     * RENAME 是原子操作，重建期间线上请求一直读旧位图，不会出现"位图被清空、所有请求都判不存在"的窗口。
     * 用管道批量 SETBIT，10 万个元素也只需几次网络往返。
     *
     * @return 写入的元素个数
     */
    public int rebuild(Collection<String> values) {
        String building = key + ":building";
        redis.delete(building);
        List<String> batch = new ArrayList<>(512);
        int count = 0;
        for (String value : values) {
            batch.add(value);
            if (batch.size() == 512) {
                writeBatch(building, batch);
                count += batch.size();
                batch.clear();
            }
        }
        if (!batch.isEmpty()) {
            writeBatch(building, batch);
            count += batch.size();
        }
        if (count == 0) {
            // 没有元素时写一个占位位，保证 key 存在；否则 contains 会按"过滤器缺失"一律放行
            redis.opsForValue().setBit(building, bitSize - 1, false);
        }
        redis.rename(building, key);
        // 重放最近一小时登记过的元素：覆盖"读库之后、RENAME 之前"新增的 ID，它们不在刚读到的全量里
        java.util.Set<String> recent = redis.opsForSet().members(recentKey());
        if (recent != null && !recent.isEmpty()) {
            writeBatch(key, new ArrayList<>(recent));
        }
        log.info("bloom filter {} rebuilt with {} elements, {} recent replayed (m={} bits, k={})",
                key, count, recent == null ? 0 : recent.size(), bitSize, hashCount);
        return count;
    }

    private void writeBatch(String targetKey, List<String> values) {
        redis.executePipelined((org.springframework.data.redis.core.RedisCallback<Object>) connection -> {
            byte[] rawKey = targetKey.getBytes(StandardCharsets.UTF_8);
            for (String value : values) {
                for (long offset : positions(value)) {
                    connection.stringCommands().setBit(rawKey, offset, true);
                }
            }
            return null;
        });
    }

    /** 位数 m。 */
    public long bitSize() {
        return bitSize;
    }

    /** 哈希次数 k。 */
    public int hashCount() {
        return hashCount;
    }

    private Object[] offsets(String value) {
        long[] positions = positions(value);
        Object[] args = new Object[positions.length];
        for (int i = 0; i < positions.length; i++) {
            args[i] = String.valueOf(positions[i]);
        }
        return args;
    }

    /** 双重哈希生成 k 个位置。 */
    long[] positions(String value) {
        byte[] digest = md5(value);
        ByteBuffer buffer = ByteBuffer.wrap(digest);
        long h1 = buffer.getLong();
        long h2 = buffer.getLong();
        long[] result = new long[hashCount];
        for (int i = 0; i < hashCount; i++) {
            long combined = h1 + i * h2;
            result[i] = Math.floorMod(combined, bitSize);
        }
        return result;
    }

    private static byte[] md5(String value) {
        try {
            return MessageDigest.getInstance("MD5").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 not available", e);
        }
    }

    static long optimalBits(long n, double p) {
        return (long) Math.ceil(-n * Math.log(p) / (Math.log(2) * Math.log(2)));
    }

    static int optimalHashes(long n, long m) {
        return Math.max(1, (int) Math.round((double) m / n * Math.log(2)));
    }

    private static DefaultRedisScript<Long> script(String path) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setScriptSource(new ResourceScriptSource(new ClassPathResource(path)));
        script.setResultType(Long.class);
        return script;
    }
}
