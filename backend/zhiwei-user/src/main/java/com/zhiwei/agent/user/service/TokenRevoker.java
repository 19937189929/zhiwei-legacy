package com.zhiwei.agent.user.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.common.jwt.JwtProperties;
import com.zhiwei.agent.common.redis.RedisKeys;
import com.zhiwei.agent.user.entity.ApiToken;
import com.zhiwei.agent.user.entity.RefreshToken;
import com.zhiwei.agent.user.mapper.ApiTokenMapper;
import com.zhiwei.agent.user.mapper.RefreshTokenMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * 令牌吊销：同时处理"刷新令牌落库吊销"、"个人访问令牌（MCP）落库吊销"和"访问令牌的 Redis 吊销点"。
 * <p>
 * 访问令牌是无状态 JWT，服务端无法逐条作废，只能在 Redis 记一个时间点：
 * 网关校验时若 {@code token.iat <= revokedBefore} 就拒绝。吊销点只需保留到旧令牌自然过期，
 * 所以 TTL 取访问令牌有效期再加 1 分钟，过期后旧令牌已经无效，记录没有意义。
 * <p>
 * 时间精度与边界：JWT 的 iat 精确到秒，Redis 中记录的 epoch 秒也做了截断。
 * 因此"与吊销操作同一秒签发"的令牌也会被判定为已吊销；这属于有意的保守处理——
 * 宁可让用户重新登录一次，也不要放行一枚可能属于旧身份的令牌。
 */
@Component
public class TokenRevoker {

    private static final Logger log = LoggerFactory.getLogger(TokenRevoker.class);
    /** 吊销点在访问令牌过期后再多留 1 分钟，覆盖网关与账号服务的时钟误差。 */
    private static final Duration GRACE = Duration.ofSeconds(60);

    private final RefreshTokenMapper refreshTokenMapper;
    /** 直接用 Mapper 而不是 ApiTokenService：后者依赖 UserService，而 UserService 依赖本类，会形成循环依赖。 */
    private final ApiTokenMapper apiTokenMapper;
    private final StringRedisTemplate redis;
    private final JwtProperties jwtProperties;

    public TokenRevoker(RefreshTokenMapper refreshTokenMapper, ApiTokenMapper apiTokenMapper,
                        StringRedisTemplate redis, JwtProperties jwtProperties) {
        this.refreshTokenMapper = refreshTokenMapper;
        this.apiTokenMapper = apiTokenMapper;
        this.redis = redis;
        this.jwtProperties = jwtProperties;
    }

    /**
     * 吊销某用户的全部登录状态：刷新令牌、个人访问令牌落库置为已吊销，并写入访问令牌吊销点。
     * 个人访问令牌必须一起吊销：它长期有效，改密后若还能用，等于改密没有生效。
     * <p>
     * 两步的失败策略不同：数据库吊销是主状态，失败要抛出（由事务回滚）；
     * Redis 只是网关的加速判断，写失败只记日志——否则 Redis 一抖，用户连改密码都做不到。
     */
    public void revokeAll(Long userId) {
        refreshTokenMapper.update(null, Wrappers.<RefreshToken>lambdaUpdate()
                .set(RefreshToken::getRevoked, 1)
                .eq(RefreshToken::getUserId, userId)
                .eq(RefreshToken::getRevoked, 0));
        apiTokenMapper.update(null, Wrappers.<ApiToken>lambdaUpdate()
                .set(ApiToken::getRevoked, 1)
                .eq(ApiToken::getUserId, userId)
                .eq(ApiToken::getRevoked, 0));
        try {
            Duration ttl = jwtProperties.getAccessTtl().plus(GRACE);
            redis.opsForValue().set(RedisKeys.revokedBefore(userId),
                    String.valueOf(Instant.now().getEpochSecond()), ttl);
        } catch (Exception e) {
            log.warn("write revoked marker failed, userId={}, access tokens will survive until expiry", userId, e);
        }
    }
}
