package com.zhiwei.agent.user.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * 只引入 spring-security-crypto，不引入整套 Spring Security。
 * 认证由网关 + 自定义拦截器完成；这里只借用经过验证的密码哈希实现，避免自己造轮子。
 */
@Configuration(proxyBeanMethods = false)
public class SecurityConfig {

    /**
     * BCrypt，强度 10（即 2^10 轮），单次计算约几十毫秒：足以拖慢离线暴力破解，又不会明显拖慢登录。
     * 生成的摘要自带随机盐，相同密码每次结果都不同。
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(10);
    }
}
