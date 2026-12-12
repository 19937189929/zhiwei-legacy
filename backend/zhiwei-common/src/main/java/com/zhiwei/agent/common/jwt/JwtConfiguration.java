package com.zhiwei.agent.common.jwt;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * JWT 自动装配。用户服务签发、网关校验、各服务只读取上下文，均共用这一个 Bean。
 * <p>
 * 通过 META-INF/spring/...AutoConfiguration.imports 注册，依赖 zhiwei-common 即生效，无需包扫描。
 */
@AutoConfiguration
@EnableConfigurationProperties(JwtProperties.class)
public class JwtConfiguration {

    /**
     * 令牌服务。构造时校验密钥长度，密钥过短会让应用启动失败。
     */
    @Bean
    public JwtTokenService jwtTokenService(JwtProperties properties) {
        return new JwtTokenService(properties);
    }
}
