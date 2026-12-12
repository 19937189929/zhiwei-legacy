package com.zhiwei.agent.common.config;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/**
 * 限流阈值的自动装配：网关、对话服务、账号服务都从这个 Bean 读取当前阈值。
 * <p>
 * 通过 META-INF/spring/...AutoConfiguration.imports 注册，依赖 zhiwei-common 即生效。
 */
@AutoConfiguration
@EnableConfigurationProperties(RateLimitProperties.class)
public class RateLimitConfiguration {
}
