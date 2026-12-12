package com.zhiwei.agent.user.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 登录审计，对应表 sys_audit_login。成功、失败、被拒绝的登录都留一行。
 * <p>
 * 没有继承 BaseEntity：审计记录只追加、不修改、不删除，不需要 updated_at 和逻辑删除。
 * username 是登录名快照而不是外键查询结果：账号被改名或删除后，审计仍要能还原当时是谁在登录。
 */
@Data
@TableName("sys_audit_login")
public class LoginAudit {

    /** 主键，雪花 ID。 */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 所属租户；租户编码无法识别、刷新令牌无效等无法定位租户的记录写 0。显式赋值，不依赖租户上下文。 */
    private Long tenantId;

    /** 账号 ID；用户名不存在（撞库尝试）时为 null，因为此时没有可关联的账号。 */
    private Long userId;

    /** 登录名快照，最长 64 字符。 */
    private String username;

    /** 1 成功，0 失败。与 TINYINT 列保持一致，不用 Boolean。 */
    private Integer success;

    /** 失败原因：密码错误 / 账号停用 / 已锁定 / 令牌刷新失败等；成功时为 null。 */
    private String reason;

    /** 客户端 IP，取 X-Forwarded-For 首段，否则取直连地址。 */
    private String ip;

    /** User-Agent，截断到 255 字符，超长会撑爆列宽并导致整条审计写入失败。 */
    private String userAgent;

    /** 登录时间，由数据库 DEFAULT CURRENT_TIMESTAMP 填充，应用不赋值。 */
    private LocalDateTime createdAt;
}
