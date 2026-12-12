package com.zhiwei.agent.common.jwt;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * JWT 配置。密钥只从环境变量 / Nacos 注入，仓库里的默认值仅用于本地启动，
 * 上线前务必替换，且长度不短于 32 字节（HS256 的最低要求）。
 * <p>
 * 网关与用户服务必须使用相同的 secret 和 issuer，否则网关验签失败，所有请求返回 401。
 */
@Data
@ConfigurationProperties(prefix = "agent.jwt")
public class JwtProperties {

    /** HMAC 签名密钥，UTF-8 编码后不少于 32 字节，对应 agent.jwt.secret。 */
    private String secret = "zhiwei-local-dev-secret-change-me-0123456789abcdef";
    /** 签发者（iss claim），校验时要求一致，防止其他系统签发的令牌被接受。 */
    private String issuer = "zhiwei-agent";
    /** 访问令牌有效期，默认 30 分钟；过期后前端用刷新令牌换新。 */
    private Duration accessTtl = Duration.ofMinutes(30);
    /** 刷新令牌有效期，默认 7 天，写入 sys_refresh_token.expires_at。 */
    private Duration refreshTtl = Duration.ofDays(7);
}
