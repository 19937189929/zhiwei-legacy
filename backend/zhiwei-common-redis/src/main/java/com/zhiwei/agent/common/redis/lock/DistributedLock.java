package com.zhiwei.agent.common.redis.lock;

import com.zhiwei.agent.common.redis.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scripting.support.ResourceScriptSource;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 基于 Redis 的分布式互斥锁。
 * <p>
 * 加锁：{@code SET key token NX PX ttl}，一条命令同时完成"不存在才写入"和"设置过期时间"，
 * 不会出现 SETNX 成功后进程崩溃、EXPIRE 没来得及执行导致的死锁。
 * 解锁：Lua 脚本比较令牌后再删除（见 lua/unlock.lua），防止误删别人的锁。
 * <p>
 * 取舍：没有实现看门狗续期，调用方必须把 TTL 设得大于业务最长执行时间；
 * 也不是 Redlock（单 Redis 节点主从切换时可能丢锁）。本项目的锁都用于"避免重复执行"
 * （定时任务、重建索引、同一会话并发提问、同一用户并发上传），偶发失效的后果只是重复执行一次，可以接受。
 */
public class DistributedLock {

    private static final Logger log = LoggerFactory.getLogger(DistributedLock.class);

    private final StringRedisTemplate redis;
    private final DefaultRedisScript<Long> unlockScript;

    public DistributedLock(StringRedisTemplate redis) {
        this.redis = redis;
        this.unlockScript = new DefaultRedisScript<>();
        this.unlockScript.setScriptSource(new ResourceScriptSource(new ClassPathResource("lua/unlock.lua")));
        this.unlockScript.setResultType(Long.class);
    }

    /**
     * 尝试加锁，不等待。
     *
     * @param name 锁名，最终 key 为 {@code zw:lock:{name}}
     * @param ttl  锁的最长持有时间，到期自动释放
     * @return 加锁成功返回句柄（try-with-resources 自动释放）；已被占用返回 empty
     */
    public Optional<Handle> tryLock(String name, Duration ttl) {
        String key = RedisKeys.lock(name);
        String token = UUID.randomUUID().toString();
        Boolean ok = redis.opsForValue().setIfAbsent(key, token, ttl);
        return Boolean.TRUE.equals(ok) ? Optional.of(new Handle(key, token)) : Optional.empty();
    }

    /**
     * 在锁内执行任务；锁被占用时执行 onBusy（通常是抛"操作进行中"的业务异常）。
     */
    public <T> T executeOrElse(String name, Duration ttl, Supplier<T> task, Supplier<T> onBusy) {
        Optional<Handle> handle = tryLock(name, ttl);
        if (handle.isEmpty()) {
            return onBusy.get();
        }
        try (Handle ignored = handle.get()) {
            return task.get();
        }
    }

    /** 加锁成功后的句柄，close 即解锁；重复 close 是安全的。 */
    public final class Handle implements AutoCloseable {

        private final String key;
        private final String token;
        private volatile boolean released;

        private Handle(String key, String token) {
            this.key = key;
            this.token = token;
        }

        /** 锁 key。 */
        public String key() {
            return key;
        }

        @Override
        public void close() {
            if (released) {
                return;
            }
            released = true;
            try {
                redis.execute(unlockScript, List.of(key), token);
            } catch (Exception e) {
                // 解锁失败不抛出：锁会在 TTL 到期后自动释放，业务结果已经产生，不应该被解锁异常推翻
                log.warn("release lock {} failed", key, e);
            }
        }
    }
}
