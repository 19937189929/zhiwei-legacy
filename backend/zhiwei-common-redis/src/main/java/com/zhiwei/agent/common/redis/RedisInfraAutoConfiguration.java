package com.zhiwei.agent.common.redis;

import tools.jackson.databind.ObjectMapper;
import com.zhiwei.agent.common.redis.cache.CacheClient;
import com.zhiwei.agent.common.redis.cache.TwoLevelCache;
import com.zhiwei.agent.common.redis.limit.RedisRateLimiter;
import com.zhiwei.agent.common.redis.lock.DistributedLock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.time.Duration;

/**
 * Redis 基础组件的自动装配。依赖 zhiwei-common-redis 的服务直接注入
 * {@link DistributedLock}、{@link CacheClient}、{@link RedisRateLimiter} 即可。
 * <p>
 * 排在 Spring Boot 的 DataRedisAutoConfiguration 之后，复用它创建的 StringRedisTemplate（Lettuce 连接）。
 * 统一使用字符串序列化：key / value 在 redis-cli 里可直接阅读，不会出现 JDK 序列化的乱码。
 */
@AutoConfiguration(after = {DataRedisAutoConfiguration.class, JacksonAutoConfiguration.class})
@ConditionalOnBean(StringRedisTemplate.class)
public class RedisInfraAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public DistributedLock distributedLock(StringRedisTemplate redis) {
        return new DistributedLock(redis);
    }

    @Bean
    @ConditionalOnMissingBean
    public CacheClient cacheClient(StringRedisTemplate redis, ObjectProvider<ObjectMapper> objectMapper,
                                   DistributedLock lock) {
        return new CacheClient(redis, objectMapper.getIfAvailable(ObjectMapper::new), lock);
    }

    @Bean
    @ConditionalOnMissingBean
    public RedisRateLimiter redisRateLimiter(StringRedisTemplate redis) {
        return new RedisRateLimiter(redis);
    }

    /**
     * 两级缓存。L1 默认 5 秒、最多 1 万条，可用 agent.cache.local-ttl / local-max-size 调整。
     */
    @Bean
    @ConditionalOnMissingBean
    public TwoLevelCache twoLevelCache(CacheClient cacheClient, StringRedisTemplate redis,
                                       ObjectProvider<ObjectMapper> objectMapper,
                                       @Value("${agent.cache.local-ttl:5s}") Duration localTtl,
                                       @Value("${agent.cache.local-max-size:10000}") long localMaxSize) {
        return new TwoLevelCache(cacheClient, redis, objectMapper.getIfAvailable(ObjectMapper::new),
                localTtl, localMaxSize);
    }

    /**
     * 订阅缓存失效广播。监听器容器自带线程池，消息处理不会阻塞 Redis 连接。
     */
    @Bean
    @ConditionalOnMissingBean(name = "cacheEvictListenerContainer")
    public RedisMessageListenerContainer cacheEvictListenerContainer(RedisConnectionFactory connectionFactory,
                                                                     TwoLevelCache twoLevelCache) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(twoLevelCache, new ChannelTopic(TwoLevelCache.EVICT_CHANNEL));
        return container;
    }
}
