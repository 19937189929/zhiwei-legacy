package com.zhiwei.agent.common.web.config;

import tools.jackson.databind.ObjectMapper;
import com.zhiwei.agent.common.config.InternalProperties;
import com.zhiwei.agent.common.crypto.SecretCipher;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import com.zhiwei.agent.common.web.exception.GlobalExceptionHandler;
import com.zhiwei.agent.common.web.filter.InternalAuthFilter;
import com.zhiwei.agent.common.web.filter.RequestIdFilter;
import com.zhiwei.agent.common.web.interceptor.UserContextInterceptor;
import com.zhiwei.agent.common.web.resolver.CurrentUserArgumentResolver;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;

/**
 * Servlet 服务的公共 Web 装配。
 * 业务服务只需依赖 zhiwei-common-web，就能自动获得：
 * 请求标识、内部接口鉴权、用户上下文、@CurrentUser 参数、Long 序列化约定。
 * <p>
 * 通过 META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports 注册为自动配置，
 * 业务服务的包名（如 com.zhiwei.agent.chat）扫描不到这里，也不需要在启动类上额外 @Import。
 * <p>
 * 网关基于 WebFlux，不依赖这个模块。
 */
@AutoConfiguration
@EnableConfigurationProperties(InternalProperties.class)
public class WebCommonConfiguration implements WebMvcConfigurer {

    /**
     * 敏感配置的加解密（模型服务 API 密钥、PDF 打开密码），密钥由 INTERNAL_TOKEN 派生，
     * 与 AI 服务 app/services/provider.py 的解密规则一致。
     */
    @Bean
    @ConditionalOnMissingBean
    public SecretCipher secretCipher(InternalProperties properties) {
        return new SecretCipher(properties.getToken());
    }

    /** 统一异常处理。它不在组件扫描范围内，所以要在这里显式注册。 */
    @Bean
    public GlobalExceptionHandler globalExceptionHandler() {
        return new GlobalExceptionHandler();
    }

    /** 请求 ID 过滤器排在最前面，保证后续所有过滤器和业务代码的日志都带 requestId。 */
    @Bean
    public FilterRegistrationBean<RequestIdFilter> requestIdFilter() {
        FilterRegistrationBean<RequestIdFilter> bean = new FilterRegistrationBean<>(new RequestIdFilter());
        bean.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return bean;
    }

    /**
     * 内部接口令牌校验，只挂在 /internal/* 上（Servlet 的 URL 模式里 /* 已经包含多级子路径）。
     * 顺序在请求 ID 之后，校验失败的日志也能带上 requestId。
     */
    @Bean
    public FilterRegistrationBean<InternalAuthFilter> internalAuthFilter(InternalProperties properties,
                                                                         ObjectMapper objectMapper) {
        FilterRegistrationBean<InternalAuthFilter> bean =
                new FilterRegistrationBean<>(new InternalAuthFilter(properties, objectMapper));
        bean.addUrlPatterns("/internal/*");
        bean.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return bean;
    }

    /** 对所有路径还原用户上下文；没有身份头的请求不会被拦截，只是上下文为空。 */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new UserContextInterceptor()).addPathPatterns("/**");
    }

    /** 注册 @CurrentUser 参数解析器。 */
    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(new CurrentUserArgumentResolver());
    }
}
