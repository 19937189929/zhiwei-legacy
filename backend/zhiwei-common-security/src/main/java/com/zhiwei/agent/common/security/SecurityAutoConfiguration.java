package com.zhiwei.agent.common.security;

import tools.jackson.databind.ObjectMapper;
import com.zhiwei.agent.api.feign.UserInternalClient;
import com.zhiwei.agent.common.redis.RedisInfraAutoConfiguration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 权限框架装配。依赖本模块的服务：
 * <ul>
 *   <li>知识 / 对话 / 运营服务：{@code @EnableFeignClients} 需要扫描到 {@link UserInternalClient}，
 *       默认用 Feign 从账号服务加载授权快照；</li>
 *   <li>账号服务：自己注册一个查库的 {@link AuthorizationLoader} bean，覆盖 Feign 实现。</li>
 * </ul>
 */
@AutoConfiguration(after = RedisInfraAutoConfiguration.class)
@ConditionalOnBean(StringRedisTemplate.class)
public class SecurityAutoConfiguration {

    /**
     * 授权服务。加载器优先用服务自己注册的（账号服务），否则用 Feign。
     * 用 ObjectProvider 延迟解析：自动配置阶段 Feign 客户端和业务 bean 都可能还没注册，
     * 用 @ConditionalOnBean 判断会因为注册顺序而误判。
     */
    @Bean
    @ConditionalOnMissingBean
    public AuthorizationService authorizationService(StringRedisTemplate redis, ObjectMapper objectMapper,
                                                     ObjectProvider<AuthorizationLoader> loaders,
                                                     ObjectProvider<UserInternalClient> userClient) {
        AuthorizationLoader loader = loaders.getIfAvailable();
        if (loader == null) {
            loader = userId -> new FeignAuthorizationLoader(userClient.getObject()).load(userId);
        }
        return new AuthorizationService(redis, objectMapper, loader);
    }

    @Bean
    @ConditionalOnMissingBean
    public PermissionAspect permissionAspect(AuthorizationService authorizationService) {
        return new PermissionAspect(authorizationService);
    }
}
