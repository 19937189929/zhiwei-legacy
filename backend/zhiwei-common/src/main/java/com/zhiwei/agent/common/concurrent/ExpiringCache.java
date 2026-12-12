package com.zhiwei.agent.common.concurrent;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.locks.StampedLock;
import java.util.function.Supplier;

/**
 * 带 TTL 的进程内缓存。
 * <p>
 * 用于缓存变更不频繁、读取频繁的数据（如 Agent 配置、知识库元信息），
 * 减少跨服务调用。StampedLock 的乐观读适合"读多写极少"的场景：
 * 读路径几乎无锁，配置刷新时短暂升级为写锁。
 * <p>
 * 当前实现读路径使用的是悲观读锁（readLock），多个读线程之间仍然可以并发，只与写锁互斥。
 * 容量淘汰策略是"满了整体清空"而不是 LRU：缓存的都是少量配置类数据，正常不会触顶，
 * 触顶只作为防内存泄漏的保险，代价是下一轮集中回源。
 * <p>
 * 注意：进程内缓存只能保证最终一致，不允许把它用于余额、库存等强一致场景。
 * 多实例部署时各实例缓存互不感知，修改方只能失效本实例，其他实例要等 TTL 到期。
 *
 * @param <K> 缓存键类型，需正确实现 equals / hashCode
 * @param <V> 缓存值类型；值为 null 不会被缓存
 */
public final class ExpiringCache<K, V> {

    /**
     * 缓存条目。
     *
     * @param value          缓存值
     * @param expireAtMillis 过期时刻，epoch 毫秒；当前时间大于等于它即视为过期
     */
    private record Entry<V>(V value, long expireAtMillis) {
    }

    /** 实际存储。非线程安全的 HashMap，所有访问都在 lock 保护下进行。 */
    private final Map<K, Entry<V>> store = new HashMap<>();
    /** 保护 store 的读写锁。StampedLock 不可重入，持锁期间不能再调用本类其他加锁方法。 */
    private final StampedLock lock = new StampedLock();
    /** 每个条目写入后的存活时间，单位毫秒。 */
    private final long ttlMillis;
    /** 条目数上限，达到后下一次写入会先清空全部条目。 */
    private final int maxSize;

    /**
     * @param ttlMillis 条目存活时间，单位毫秒
     * @param maxSize   最大条目数，达到后整体清空
     */
    public ExpiringCache(long ttlMillis, int maxSize) {
        this.ttlMillis = ttlMillis;
        this.maxSize = maxSize;
    }

    /**
     * 读取未过期的缓存值，不触发回源。
     *
     * @return 缓存值；不存在或已过期返回 null（过期条目不在此处删除，等待下次写入覆盖）
     */
    public V get(K key) {
        long stamp = lock.readLock();
        try {
            Entry<V> entry = store.get(key);
            return entry != null && entry.expireAtMillis() > System.currentTimeMillis() ? entry.value() : null;
        } finally {
            lock.unlockRead(stamp);
        }
    }

    /**
     * 读取缓存，未命中或已过期时调用 loader 回源并写入缓存。
     * <p>
     * 同一时刻只有一个线程执行 loader，其他线程在写锁上排队，拿到锁后直接命中刚写入的值。
     *
     * @param key    缓存键
     * @param loader 回源函数，返回 null 表示数据不存在，此时不缓存（下次仍会回源）
     * @return 缓存值或 loader 的返回值
     */
    public V getOrLoad(K key, Supplier<V> loader) {
        long stamp = lock.readLock();
        try {
            Entry<V> entry = store.get(key);
            if (entry != null && entry.expireAtMillis() > System.currentTimeMillis()) {
                return entry.value();
            }
        } finally {
            lock.unlockRead(stamp);
        }

        // 加载放在写锁内，避免并发回源打爆下游；配置类数据量小，阻塞时间可接受。
        stamp = lock.writeLock();
        try {
            // 双重检查：释放读锁到拿到写锁之间，可能已有其他线程完成了加载
            Entry<V> entry = store.get(key);
            if (entry != null && entry.expireAtMillis() > System.currentTimeMillis()) {
                return entry.value();
            }
            V value = loader.get();
            if (value != null) {
                if (store.size() >= maxSize) {
                    store.clear();
                }
                store.put(key, new Entry<>(value, System.currentTimeMillis() + ttlMillis));
            }
            return value;
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /** 写入或覆盖缓存，TTL 从当前时刻重新计算。 */
    public void put(K key, V value) {
        long stamp = lock.writeLock();
        try {
            if (store.size() >= maxSize) {
                store.clear();
            }
            store.put(key, new Entry<>(value, System.currentTimeMillis() + ttlMillis));
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /** 删除单个键，数据被修改后调用，使本实例下次读取时回源。 */
    public void invalidate(K key) {
        long stamp = lock.writeLock();
        try {
            store.remove(key);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /** 清空全部条目。 */
    public void invalidateAll() {
        long stamp = lock.writeLock();
        try {
            store.clear();
        } finally {
            lock.unlockWrite(stamp);
        }
    }
}
