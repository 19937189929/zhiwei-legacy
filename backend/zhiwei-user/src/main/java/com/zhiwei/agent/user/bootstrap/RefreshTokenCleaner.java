package com.zhiwei.agent.user.bootstrap;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.user.entity.RefreshToken;
import com.zhiwei.agent.user.mapper.RefreshTokenMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * 清理过期刷新令牌。令牌表只增不删会持续膨胀，每天凌晨清一次。
 * 多实例部署时这个任务会重复执行，删除是幂等的，代价可以接受；若要严格单实例，可接分布式锁。
 */
@Component
public class RefreshTokenCleaner {

    private static final Logger log = LoggerFactory.getLogger(RefreshTokenCleaner.class);

    private final RefreshTokenMapper refreshTokenMapper;

    public RefreshTokenCleaner(RefreshTokenMapper refreshTokenMapper) {
        this.refreshTokenMapper = refreshTokenMapper;
    }

    /**
     * 每天 03:17 执行（cron 六位：秒 分 时 日 月 周）。选一个非整点的时间，避开其他整点任务。
     * 只删除过期超过 1 天的令牌，留一点余量方便排查刚过期的令牌相关问题。
     */
    @Scheduled(cron = "0 17 3 * * *")
    public void cleanExpired() {
        int deleted = refreshTokenMapper.delete(Wrappers.<RefreshToken>lambdaQuery()
                .lt(RefreshToken::getExpiresAt, LocalDateTime.now().minusDays(1)));
        if (deleted > 0) {
            log.info("removed {} expired refresh tokens", deleted);
        }
    }
}
