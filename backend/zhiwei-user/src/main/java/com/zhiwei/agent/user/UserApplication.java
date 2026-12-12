package com.zhiwei.agent.user;

import com.zhiwei.agent.common.config.AppTimeZone;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 用户服务启动类：账号、登录鉴权、刷新令牌、月度额度、站内通知。
 * <p>
 * EnableScheduling 用于 RefreshTokenCleaner 每天清理过期的刷新令牌。
 * MapperScan 指定 Mapper 所在包，由 MyBatis 为这些接口生成代理实现。
 */
@EnableScheduling
@MapperScan("com.zhiwei.agent.user.mapper")
@SpringBootApplication
public class UserApplication {

    public static void main(String[] args) {
        AppTimeZone.init();
        SpringApplication.run(UserApplication.class, args);
    }
}
