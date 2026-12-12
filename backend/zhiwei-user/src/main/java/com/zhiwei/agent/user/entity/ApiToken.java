package com.zhiwei.agent.user.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 个人访问令牌，对应表 sys_api_token。供 MCP 客户端（Claude Desktop、Cursor 等）长期接入知识库工具。
 * <p>
 * 与刷新令牌一样只存 SHA-256 摘要；不同的是它不轮换、可以长期有效，所以每次使用都要重新校验
 * 账号与企业状态（见 {@code ApiTokenService#verify}），改密、停用、重置密码时随刷新令牌一起吊销。
 * <p>
 * 没有继承 BaseEntity：不需要 updated_at 和逻辑删除；也不登记为租户表——校验时没有租户上下文，
 * 按摘要查出令牌后才知道它属于哪个租户。个人中心的列表按 user_id 查询，天然只看到自己的。
 */
@Data
@TableName("sys_api_token")
public class ApiToken {

    /** 主键，雪花 ID。 */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 所属租户，创建时取自令牌所属用户。 */
    private Long tenantId;

    /** 令牌所属用户，MCP 工具以他的身份和权限执行。 */
    private Long userId;

    /** 用户起的名字，用于区分多个令牌。 */
    private String name;

    /** 令牌原文前 8 位，列表展示用。 */
    private String tokenPrefix;

    /** 令牌原文的 SHA-256 十六进制摘要。 */
    private String tokenHash;

    /** 过期时间；null 表示永不过期。 */
    private LocalDateTime expiresAt;

    /** 最近一次使用时间，最多每分钟写一次库。 */
    private LocalDateTime lastUsedAt;

    /** 0 有效，1 已吊销。 */
    private Integer revoked;

    /** 创建时间，手动设置。 */
    private LocalDateTime createdAt;
}
