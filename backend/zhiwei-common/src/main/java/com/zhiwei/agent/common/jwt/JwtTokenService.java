package com.zhiwei.agent.common.jwt;

import com.zhiwei.agent.common.enums.Role;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import javax.crypto.SecretKey;

/**
 * 访问令牌的签发与校验。网关只做"验签 + 解身份"，用户服务负责签发和刷新，
 * 这样业务服务无需再依赖 Spring Security 也能拿到可信的用户身份。
 * <p>
 * 令牌载荷：sub=用户 ID，tid=租户 ID，uname=登录名，nick=昵称，role=角色名，另有 iss / iat / exp。
 * 刷新令牌不是 JWT，而是随机串，由用户服务另行管理（见 sys_refresh_token）。
 */
public class JwtTokenService {

    private static final Logger log = LoggerFactory.getLogger(JwtTokenService.class);

    /** HMAC-SHA 签名密钥，jjwt 按密钥长度自动选择 HS256 / HS384 / HS512。 */
    private final SecretKey key;
    private final JwtProperties properties;

    /**
     * @throws IllegalStateException 密钥不足 32 字节时，阻止应用以弱密钥启动
     */
    public JwtTokenService(JwtProperties properties) {
        byte[] secret = properties.getSecret().getBytes(StandardCharsets.UTF_8);
        if (secret.length < 32) {
            throw new IllegalStateException("agent.jwt.secret 至少需要 32 字节");
        }
        this.properties = properties;
        this.key = Keys.hmacShaKeyFor(secret);
    }

    /**
     * 签发访问令牌，有效期为 agent.jwt.access-ttl。
     *
     * @param user 登录用户，role 不能为空
     * @return 紧凑格式的 JWT 字符串
     */
    public String issueAccessToken(LoginUser user) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(String.valueOf(user.id()))
                .issuer(properties.getIssuer())
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(properties.getAccessTtl())))
                .claim("tid", user.tenantId())
                .claim("uname", user.username())
                .claim("nick", user.nickname())
                .claim("role", user.role().name())
                .signWith(key)
                .compact();
    }

    /**
     * 校验令牌。过期与非法令牌都返回 empty，由调用方决定提示语；
     * 内部仍记录 debug 日志，便于排查线上"偶发未登录"。
     *
     * @param token 不含 "Bearer " 前缀的 JWT，可为 null
     * @return 解析出的用户；签名错误、issuer 不符、已过期、格式错误时为 empty
     */
    public Optional<LoginUser> parse(String token) {
        return parseToken(token).map(VerifiedToken::user);
    }

    /**
     * 校验令牌并带出签发时间。
     * <p>
     * 网关用签发时间做"主动吊销"：用户改密、被停用或角色变更时，账号服务在 Redis 写入吊销时间点，
     * 签发时间早于该时间点的访问令牌即使还没过期也会被拒绝，弥补无状态 JWT 不能提前作废的缺陷。
     *
     * @param token 不含 "Bearer " 前缀的 JWT，可为 null
     * @return 校验通过的令牌；任何校验失败都返回 empty
     */
    public Optional<VerifiedToken> parseToken(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(key)
                    .requireIssuer(properties.getIssuer())
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            // sub 非数字会抛 NumberFormatException（IllegalArgumentException 子类），落到下面的 catch
            Long userId = Long.valueOf(claims.getSubject());
            Role role = Role.of(claims.get("role", String.class));
            // 旧令牌没有 tid：按平台租户处理，升级前签发的令牌在过期前仍可用
            Number tid = claims.get("tid", Number.class);
            LoginUser user = new LoginUser(
                    userId,
                    tid == null ? LoginUser.PLATFORM_TENANT_ID : tid.longValue(),
                    claims.get("uname", String.class),
                    claims.get("nick", String.class),
                    role);
            Instant issuedAt = claims.getIssuedAt() == null ? Instant.EPOCH : claims.getIssuedAt().toInstant();
            return Optional.of(new VerifiedToken(user, issuedAt));
        } catch (ExpiredJwtException e) {
            log.debug("access token expired: {}", e.getMessage());
            return Optional.empty();
        } catch (JwtException | IllegalArgumentException e) {
            log.debug("invalid access token: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /** 访问令牌有效期，单位秒，登录与刷新接口返回给前端用于提前刷新。 */
    public long accessTtlSeconds() {
        return properties.getAccessTtl().toSeconds();
    }

    /**
     * 校验通过的访问令牌。
     *
     * @param user     令牌里的用户身份
     * @param issuedAt 签发时间（iat，秒级精度）
     */
    public record VerifiedToken(LoginUser user, Instant issuedAt) {
    }
}
