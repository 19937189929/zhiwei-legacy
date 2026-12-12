package com.zhiwei.agent.chat;

import com.zhiwei.agent.common.config.AppTimeZone;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.openfeign.EnableFeignClients;

/**
 * 对话服务（zhiwei-chat）启动类，默认端口 8083。
 * <p>
 * 负责会话与消息持久化、把 Python ai-service 的 SSE 流转发给浏览器、对话结束后记账与扣减额度、答案反馈。
 * 通过 Feign 调用账号服务（查额度、扣额度）和知识服务（校验会话绑定的知识库归属）。
 * 对外接口经网关以 /api/chat/**、/api/conversations/**、/api/feedback/**、/api/usage/** 暴露；
 * /internal/chat/** 供运营后台与 Python 的用量工具调用。
 */
@EnableFeignClients(basePackages = "com.zhiwei.agent.api.feign")
@MapperScan("com.zhiwei.agent.chat.mapper")
@SpringBootApplication
public class ChatApplication {

    public static void main(String[] args) {
        AppTimeZone.init();
        SpringApplication.run(ChatApplication.class, args);
    }
}
