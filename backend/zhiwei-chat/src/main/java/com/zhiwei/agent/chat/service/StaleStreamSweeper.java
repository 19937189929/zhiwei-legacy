package com.zhiwei.agent.chat.service;

import com.zhiwei.agent.chat.mapper.ChatMessageMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;

/**
 * 兜底：把停在"生成中"的助手消息改成失败。
 * <p>
 * 正常情况下每条回答都会被 ChatService 收尾（完成、失败、超时、断开）。但进程在生成中途被杀掉（发布、OOM、宕机）时
 * 没有人收尾，消息会永远停在 STREAMING：前端一直显示"生成中"，也无法重新生成。
 * <p>
 * 阈值取 SSE 最长存活时间（5 分钟）的两倍，正在生成的回答不可能被误判；更新按 STREAMING 状态做条件更新，
 * 多实例同时执行也只会改一次，和正常收尾互不覆盖（收尾也按 STREAMING 做 CAS）。
 * 预占的额度不用处理：账号服务侧 2 分钟自动过期。
 */
@Component
public class StaleStreamSweeper {

    private static final Logger log = LoggerFactory.getLogger(StaleStreamSweeper.class);
    static final Duration STALE_AFTER = Duration.ofMinutes(10);
    static final String INTERRUPTED = "生成被中断（服务重启），请重新提问";

    private final ChatMessageMapper messageMapper;

    public StaleStreamSweeper(ChatMessageMapper messageMapper) {
        this.messageMapper = messageMapper;
    }

    @Scheduled(initialDelayString = "PT1M", fixedDelayString = "PT5M")
    public int sweep() {
        int swept = messageMapper.failStaleStreaming(LocalDateTime.now().minus(STALE_AFTER), INTERRUPTED);
        if (swept > 0) {
            log.warn("marked {} stale streaming messages as failed", swept);
        }
        return swept;
    }
}
