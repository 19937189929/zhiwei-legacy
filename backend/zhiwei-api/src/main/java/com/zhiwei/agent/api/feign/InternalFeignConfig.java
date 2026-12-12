package com.zhiwei.agent.api.feign;

import com.zhiwei.agent.common.config.InternalProperties;
import com.zhiwei.agent.common.constant.HeaderNames;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.context.UserContext;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.common.util.TraceIds;
import tools.jackson.databind.ObjectMapper;
import feign.Request;
import feign.RequestInterceptor;
import feign.codec.ErrorDecoder;
import org.springframework.beans.factory.ObjectProvider;
import org.slf4j.MDC;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.TimeUnit;

/**
 * Feign 调用的统一横切关注点：
 * 1. 自动带内部令牌，业务代码不用每次手写 header；
 * 2. 透传 requestId，SkyWalking / 日志才能把跨服务调用串起来；
 * 3. 透传当前用户（网关不会参与内部调用，下游需要知道"是谁"）。
 * 注意：本类不要加 @ComponentScan 扫描，否则会变成全局 Feign 配置。
 * <p>
 * 它只通过 @FeignClient(configuration = InternalFeignConfig.class) 引用，
 * 各服务的组件扫描范围是自己的包（如 com.zhiwei.agent.chat），不会扫描到 com.zhiwei.agent.api。
 */
@Configuration(proxyBeanMethods = false)
public class InternalFeignConfig {

    /**
     * 每次 Feign 调用前追加请求头。拦截器运行在发起调用的线程上，所以能读到当前线程的 MDC 和 UserContext；
     * 在线程池里发起调用时需要调用方自己传递上下文（DashboardService 会复制 MDC），否则相应的头不会带上。
     * 令牌取自 common-web 注册的 InternalProperties，与服务端校验使用同一份配置。
     */
    @Bean
    public RequestInterceptor internalHeadersInterceptor(InternalProperties internalProperties) {
        String token = internalProperties.getToken();
        return template -> {
            template.header(HeaderNames.INTERNAL_TOKEN, token);
            String requestId = MDC.get(TraceIds.REQUEST_ID);
            if (requestId != null) {
                template.header(HeaderNames.REQUEST_ID, requestId);
            }
            Long tenantId = TenantContext.get();
            if (tenantId != null) {
                template.header(HeaderNames.TENANT_ID, String.valueOf(tenantId));
            }
            LoginUser user = UserContext.get();
            if (user != null) {
                template.header(HeaderNames.USER_ID, String.valueOf(user.id()));
                template.header(HeaderNames.USER_ROLE, user.role().name());
                template.header(HeaderNames.USER_NAME,
                        HeaderNames.encode(user.nickname() == null ? user.username() : user.nickname()));
            }
        };
    }

    /**
     * 4xx 还原成业务异常、5xx 保持为 FeignException，见 {@link ApiResultErrorDecoder}。
     * 这是"熔断只统计故障、不统计业务拒绝"的前提。
     */
    @Bean
    public ErrorDecoder apiResultErrorDecoder(ObjectProvider<ObjectMapper> objectMapper) {
        return new ApiResultErrorDecoder(objectMapper.getIfAvailable(ObjectMapper::new));
    }

    /** 各 Feign 客户端的降级工厂。必须注册在 Feign 子上下文里，所以放在这个 per-client 配置类中。 */
    @Bean
    public DegradeFallbackFactory.UserFallback userFallback() {
        return new DegradeFallbackFactory.UserFallback();
    }

    @Bean
    public DegradeFallbackFactory.AccountStorageFallback accountStorageFallback() {
        return new DegradeFallbackFactory.AccountStorageFallback();
    }

    @Bean
    public DegradeFallbackFactory.KnowledgeFallback knowledgeFallback() {
        return new DegradeFallbackFactory.KnowledgeFallback();
    }

    @Bean
    public DegradeFallbackFactory.ChatFallback chatFallback() {
        return new DegradeFallbackFactory.ChatFallback();
    }

    /**
     * 超时：连接 2 秒、读取 10 秒；最后一个参数 true 表示跟随重定向。
     * 这是内部调用唯一的超时配置，各服务的 application.yml 不再重复定义。
     */
    @Bean
    public Request.Options feignRequestOptions() {
        return new Request.Options(2, TimeUnit.SECONDS, 10, TimeUnit.SECONDS, true);
    }
}
