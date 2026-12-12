package com.zhiwei.agent.user.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 刷新令牌，对应表 sys_refresh_token。数据库只保存 SHA-256 摘要：
 * 即使库被拖走，攻击者也无法拿摘要换新令牌。每次刷新都轮换，旧令牌立即吊销。
 * <p>
 * 没有继承 BaseEntity：这张表不需要 updated_at 和逻辑删除，过期记录由定时任务物理删除。
 */
@Data
@TableName("sys_refresh_token")
public class RefreshToken {

    /** 主键，雪花 ID。 */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 令牌所属用户，关联 sys_user.id。 */
    private Long userId;

    /** 令牌原文的 SHA-256 十六进制摘要，64 个字符；原文只在签发时返回给客户端一次。 */
    private String tokenHash;

    /** 过期时间，签发时间 + agent.jwt.refresh-ttl（默认 7 天）。 */
    private LocalDateTime expiresAt;

    /** 吊销标记：0 有效，1 已吊销（刷新轮换、登出、改密、停用账号时置 1）。 */
    private Integer revoked;

    /** 签发时间。该类没有继承 BaseEntity，不会自动填充，由 AuthService 手动设置。 */
    private LocalDateTime createdAt;
}
