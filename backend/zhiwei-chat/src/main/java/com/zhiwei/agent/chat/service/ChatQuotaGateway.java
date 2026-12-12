package com.zhiwei.agent.chat.service;

import com.zhiwei.agent.api.dto.QuotaReleaseRequest;
import com.zhiwei.agent.api.dto.QuotaReservationDto;
import com.zhiwei.agent.api.dto.QuotaReserveRequest;
import com.zhiwei.agent.api.feign.UserInternalClient;
import com.zhiwei.agent.api.support.Results;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 对话的额度预占与释放（账号服务）。结算不在这里：结算事件随回答落库的事务进入事务消息表，见 {@link AnswerRecorder}。
 * <p>
 * 账号服务用 Lua 脚本在 Redis 里维护"已用 + 进行中的预占"，只有总和不超过上限才放行，
 * 挡住"两个请求同时看到剩余 100 token、同时放行"的超卖。预占 2 分钟后自动过期，进程崩溃也不会永久占用额度。
 */
@Component
public class ChatQuotaGateway {

    private static final Logger log = LoggerFactory.getLogger(ChatQuotaGateway.class);

    private final UserInternalClient userClient;

    public ChatQuotaGateway(UserInternalClient userClient) {
        this.userClient = userClient;
    }

    /**
     * 按问题预估用量并预占。
     *
     * @return 预占句柄；账号服务降级时返回 null（不阻断提问，结束后照常记账）
     * @throws BizException 额度不足
     */
    public String reserve(Long userId, String question) {
        try {
            QuotaReservationDto reservation = Results.call(() -> userClient.reserveQuota(
                    new QuotaReserveRequest(String.valueOf(userId), estimateTokens(question))));
            if (reservation == null) {
                throw new BizException(ErrorCode.UPSTREAM_ERROR, "账号服务返回空额度");
            }
            return reservation.reservationId();
        } catch (BizException e) {
            // 只有"额度不足"是业务拒绝；账号服务熔断降级（503）等不阻断提问
            if (e.getErrorCode() == ErrorCode.QUOTA_EXCEEDED) {
                throw e;
            }
            log.warn("reserve quota degraded user={}: {}", userId, e.getMessage());
            return null;
        } catch (Exception e) {
            log.warn("reserve quota failed user={}, continue without reservation", userId, e);
            return null;
        }
    }

    /** 释放未使用的预占。失败只记日志：预占 2 分钟后自动过期。 */
    public void release(Long userId, String reservationId) {
        if (reservationId == null) {
            return;
        }
        try {
            Results.call(() -> userClient.releaseQuota(new QuotaReleaseRequest(String.valueOf(userId), reservationId)));
        } catch (Exception e) {
            log.warn("release quota failed user={} reservation={}", userId, reservationId, e);
        }
    }

    /**
     * 预估本轮消耗的 Token 数。公式刻意保守：中文大约 1 字 ≈ 1 token，提示词与检索上下文固定占 600 左右；
     * 预占偏小会让并发保护变弱，偏大则可能误伤正常用户，最终以实际消耗结算。
     */
    static int estimateTokens(String question) {
        int estimated = question.codePointCount(0, question.length()) + 600;
        return Math.clamp(estimated, 200, 8000);
    }
}
