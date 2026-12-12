package com.zhiwei.agent.common.jwt;

import com.zhiwei.agent.common.enums.Role;

/**
 * 访问令牌解析后的身份信息，也是各服务共享的用户上下文载体。
 * 只放对鉴权有用的字段，不要把整行用户数据塞进 Token：菜单、权限码、数据范围放在授权快照里
 * （见 zhiwei-common-security 的 AuthorizationService），权限变更不需要重新签发令牌。
 * <p>
 * 来源有两处：网关从 JWT 解析；业务服务的 UserContextInterceptor 从 X-User-* / X-Tenant-Id 请求头还原。
 * 后者只有一个展示名头，因此 username 与 nickname 会被填成同一个值。
 *
 * @param id       用户 ID，对应 sys_user.id
 * @param tenantId 所属租户 ID，对应 sys_user.tenant_id；1 为平台运营方
 * @param username 登录名，对应 sys_user.username；在业务服务中可能是昵称（见上）
 * @param nickname 昵称，对应 sys_user.nickname，可能为 null
 * @param role     账号类型（粗粒度），不为 null；细粒度权限以授权快照为准
 */
public record LoginUser(Long id, Long tenantId, String username, String nickname, Role role) {

    /** 平台运营方租户 ID。 */
    public static final long PLATFORM_TENANT_ID = 1L;

    /** 账号类型是否为管理员（仅用于兼容与展示，权限判断请用 @RequirePermission）。 */
    public boolean isAdmin() {
        return role == Role.ADMIN;
    }

    /** 是否属于平台运营方租户。 */
    public boolean isPlatformTenant() {
        return tenantId != null && tenantId == PLATFORM_TENANT_ID;
    }
}
