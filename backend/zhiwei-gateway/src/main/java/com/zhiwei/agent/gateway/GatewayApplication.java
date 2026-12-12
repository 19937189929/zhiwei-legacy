package com.zhiwei.agent.gateway;

import com.zhiwei.agent.common.config.AppTimeZone;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;

/**
 * 网关入口（Spring Cloud Gateway，WebFlux 模型）。
 * 只做跨服务的横切能力：鉴权、身份透传、限流、路由。
 * 不承载业务逻辑，避免网关变成第二个单体。
 * <p>
 * 路由表在 application.yml 中静态声明，目标服务通过 Nacos 服务发现解析（lb://）。
 * 全局过滤器按 RequestId → RateLimit → Auth 的顺序执行。
 */
@EnableDiscoveryClient
@SpringBootApplication
public class GatewayApplication {

    public static void main(String[] args) {
        AppTimeZone.init();
        SpringApplication.run(GatewayApplication.class, args);
    }
}
