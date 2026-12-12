package com.zhiwei.agent.admin;

import com.zhiwei.agent.common.config.AppTimeZone;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 运营后台服务启动类：看板、用户运营、文档运维、反馈处理、Agent 配置、导出与审计。
 * <p>
 * 运营后台自己只有四张表（agent_config、sys_operation_log、export_task、sys_export_quota），
 * 用户、文档、对话数据都通过 Feign 调用对应服务的 /internal 接口获取，不跨库读写。
 * <p>
 * EnableFeignClients 扫描 zhiwei-api 里的 Feign 接口；EnableAsync 开启 @Async 支持（目前没有用到），
 * 导出任务走 MQ，看板聚合用自建线程池。
 */
@EnableAsync
@EnableScheduling
@EnableFeignClients(basePackages = "com.zhiwei.agent.api.feign")
@MapperScan("com.zhiwei.agent.admin.mapper")
@SpringBootApplication
public class AdminApplication {

    public static void main(String[] args) {
        AppTimeZone.init();
        SpringApplication.run(AdminApplication.class, args);
    }
}
