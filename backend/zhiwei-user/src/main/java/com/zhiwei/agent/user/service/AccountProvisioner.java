package com.zhiwei.agent.user.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.enums.Role;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.user.entity.SysRole;
import com.zhiwei.agent.user.entity.SysTenant;
import com.zhiwei.agent.user.entity.SysUser;
import com.zhiwei.agent.user.entity.SysUserRole;
import com.zhiwei.agent.user.mapper.SysRoleMapper;
import com.zhiwei.agent.user.mapper.SysTenantMapper;
import com.zhiwei.agent.user.mapper.SysUserMapper;
import com.zhiwei.agent.user.mapper.SysUserRoleMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.Collection;
import java.util.List;

/**
 * 开通账号的唯一入口：注册、管理员新增成员、开通租户时的初始管理员、启动种子都走这里，
 * 保证四件事一定同时发生——
 * <ol>
 *   <li>写 sys_user（显式带 tenant_id，系统上下文中调用也安全）；</li>
 *   <li>写 sys_user_role，并同步 sys_user.role 这个粗粒度标记（持有 TENANT_ADMIN 即 ADMIN）；</li>
 *   <li>初始化 user_quota（Token 与存储默认都不限，企业管理员可以单独设置上限）。</li>
 * </ol>
 * 调用方负责事务与权限判断。
 */
@Component
public class AccountProvisioner {

    private final SysUserMapper userMapper;
    private final SysUserRoleMapper userRoleMapper;
    private final SysRoleMapper roleMapper;
    private final SysTenantMapper tenantMapper;
    private final QuotaService quotaService;
    private final PasswordEncoder passwordEncoder;

    public AccountProvisioner(SysUserMapper userMapper, SysUserRoleMapper userRoleMapper, SysRoleMapper roleMapper,
                              SysTenantMapper tenantMapper,
                              QuotaService quotaService, PasswordEncoder passwordEncoder) {
        this.userMapper = userMapper;
        this.userRoleMapper = userRoleMapper;
        this.roleMapper = roleMapper;
        this.tenantMapper = tenantMapper;
        this.quotaService = quotaService;
        this.passwordEncoder = passwordEncoder;
    }

    /** 开通账号所需的信息。 */
    public record NewAccount(Long tenantId, Long deptId, String username, String nickname, String email,
                             String rawPassword, Collection<Long> roleIds) {
    }

    /**
     * 开通账号。
     *
     * @return 新账号
     * @throws BizException 租户不存在（404）、用户名在租户内已存在（409）
     */
    public SysUser create(NewAccount account) {
        return TenantContext.callAs(account.tenantId(), () -> doCreate(account));
    }

    private SysUser doCreate(NewAccount account) {
        SysTenant tenant = tenantMapper.selectById(account.tenantId());
        if (tenant == null) {
            throw BizException.notFound("租户不存在");
        }
        String username = account.username().strip();
        if (userMapper.exists(Wrappers.<SysUser>lambdaQuery().eq(SysUser::getUsername, username))) {
            throw new BizException(ErrorCode.CONFLICT, "用户名已被占用");
        }
        SysUser user = new SysUser();
        user.setTenantId(tenant.getId());
        user.setDeptId(account.deptId());
        user.setUsername(username);
        user.setPasswordHash(passwordEncoder.encode(account.rawPassword()));
        user.setNickname(StringUtils.hasText(account.nickname()) ? account.nickname().strip() : username);
        user.setEmail(StringUtils.hasText(account.email()) ? account.email().strip() : null);
        user.setRole(Role.USER.name());
        user.setStatus(1);
        try {
            userMapper.insert(user);
        } catch (DuplicateKeyException e) {
            // 并发开通同名账号时由 uk(tenant_id, username) 兜底
            throw new BizException(ErrorCode.CONFLICT, "用户名已被占用");
        }
        assignRoles(user, account.roleIds());
        quotaService.ensureQuota(user.getId(), tenant.getId());
        return user;
    }

    /**
     * 覆盖账号的角色，并同步 sys_user.role 粗粒度标记。角色必须属于账号所在租户（由租户拦截器保证查不到别的租户的角色）。
     *
     * @return 生效的角色
     */
    public List<SysRole> assignRoles(SysUser user, Collection<Long> roleIds) {
        List<SysRole> roles = roleIds == null || roleIds.isEmpty() ? List.of()
                : roleMapper.selectList(Wrappers.<SysRole>lambdaQuery()
                .eq(SysRole::getTenantId, user.getTenantId())
                .in(SysRole::getId, roleIds));
        if (roleIds != null && roles.size() != roleIds.stream().distinct().count()) {
            throw BizException.badRequest("包含不存在或不属于本企业的角色");
        }
        userRoleMapper.delete(Wrappers.<SysUserRole>lambdaQuery().eq(SysUserRole::getUserId, user.getId()));
        for (SysRole role : roles) {
            userRoleMapper.insert(new SysUserRole(user.getId(), role.getId()));
        }
        String coarse = roles.stream().anyMatch(r -> SysRole.TENANT_ADMIN.equals(r.getCode()))
                ? Role.ADMIN.name() : Role.USER.name();
        if (!coarse.equals(user.getRole())) {
            user.setRole(coarse);
            userMapper.update(null, Wrappers.<SysUser>lambdaUpdate()
                    .set(SysUser::getRole, coarse)
                    .eq(SysUser::getId, user.getId()));
        }
        return roles;
    }

    /** 租户内指定编码的角色 ID。 */
    public Long roleIdOf(Long tenantId, String code) {
        SysRole role = roleMapper.selectOne(Wrappers.<SysRole>lambdaQuery()
                .eq(SysRole::getTenantId, tenantId)
                .eq(SysRole::getCode, code));
        if (role == null) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "租户缺少内置角色 " + code);
        }
        return role.getId();
    }
}
