package com.zhiwei.agent.user.service;

import com.zhiwei.agent.user.mapper.SysTenantMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.api.dto.UserQuotaDto;
import com.zhiwei.agent.common.api.PageResult;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.context.UserContext;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.security.AuthorizationService;
import com.zhiwei.agent.common.security.DataScopeFilter;
import com.zhiwei.agent.common.util.Ids;
import com.zhiwei.agent.user.dto.SystemDtos.IdView;
import com.zhiwei.agent.user.dto.SystemDtos.QuotaRequest;
import com.zhiwei.agent.user.dto.SystemDtos.RoleBrief;
import com.zhiwei.agent.user.dto.SystemDtos.UserCreateRequest;
import com.zhiwei.agent.user.dto.SystemDtos.UserEditRequest;
import com.zhiwei.agent.user.dto.SystemDtos.UserView;
import com.zhiwei.agent.user.entity.SysRole;
import com.zhiwei.agent.user.entity.SysUser;
import com.zhiwei.agent.user.mapper.SysRoleMapper;
import com.zhiwei.agent.user.mapper.SysUserMapper;
import com.zhiwei.agent.user.mapper.row.UserRoleRow;
import com.zhiwei.agent.user.mapper.row.UserRow;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 用户管理（企业成员）。
 * <p>
 * 数据权限：列表只返回操作人数据范围内的成员；编辑、分配角色、调额度、重置密码都要求目标成员在范围内，
 * 调整部门时新部门也必须在范围内——部门负责人只能管自己那棵子树里的人，也不能把人"挪"出去再挪回来。
 * <p>
 * 防越权：
 * <ul>
 *   <li>授予或摘除 TENANT_ADMIN 只能由租户管理员（或平台超级管理员）操作；</li>
 *   <li>非管理员不能重置管理员的密码、不能停用管理员；</li>
 *   <li>不能停用自己；租户里最后一个正常状态的管理员不能被停用或摘掉管理员角色。</li>
 * </ul>
 */
@Service
public class SystemUserService {

    private final SysTenantMapper tenantMapper;
    private final SysUserMapper userMapper;
    private final SysRoleMapper roleMapper;
    private final AccountProvisioner provisioner;
    private final DeptService deptService;
    private final QuotaService quotaService;
    private final TokenRevoker tokenRevoker;
    private final PasswordEncoder passwordEncoder;
    private final AuthorizationService authorizationService;
    private final DirectoryEvents directoryEvents;

    public SystemUserService(SysUserMapper userMapper, SysRoleMapper roleMapper, AccountProvisioner provisioner,
                             DeptService deptService, QuotaService quotaService, TokenRevoker tokenRevoker,
                             PasswordEncoder passwordEncoder, AuthorizationService authorizationService,
                             DirectoryEvents directoryEvents,
                             SysTenantMapper tenantMapper) {
        this.tenantMapper = tenantMapper;
        this.directoryEvents = directoryEvents;
        this.userMapper = userMapper;
        this.roleMapper = roleMapper;
        this.provisioner = provisioner;
        this.deptService = deptService;
        this.quotaService = quotaService;
        this.tokenRevoker = tokenRevoker;
        this.passwordEncoder = passwordEncoder;
        this.authorizationService = authorizationService;
    }

    public PageResult<UserView> page(long page, long size, String keyword, Long deptId, Long roleId, Integer status) {
        DataScopeFilter scope = authorizationService.dataScope();
        var result = userMapper.pageSystem(new Page<>(page, size),
                StringUtils.hasText(keyword) ? keyword.strip() : null, deptId, roleId, status, scope);
        List<Long> ids = result.getRecords().stream().map(UserRow::getId).toList();
        Map<Long, List<RoleBrief>> roles = ids.isEmpty() ? Map.of()
                : roleMapper.selectRolesOfUsers(ids).stream().collect(Collectors.groupingBy(UserRoleRow::getUserId,
                Collectors.mapping(r -> new RoleBrief(String.valueOf(r.getRoleId()), r.getCode(), r.getName()),
                        Collectors.toList())));
        Map<Long, UserQuotaDto> quotas = quotaService.byUserIds(ids);
        List<UserView> records = result.getRecords().stream().map(u -> {
            UserQuotaDto q = quotas.get(u.getId());
            return new UserView(String.valueOf(u.getId()), u.getUsername(), u.getNickname(), u.getEmail(),
                    u.getDeptId() == null ? null : String.valueOf(u.getDeptId()), u.getDeptName(),
                    u.getStatus() == null ? 1 : u.getStatus(), roles.getOrDefault(u.getId(), List.of()),
                    q == null ? null : q.monthlyLimit(), q == null ? 0 : q.usedTokens(),
                    q == null ? null : q.storageLimitBytes(), q == null ? 0 : q.usedStorageBytes(),
                    u.getLastLoginAt(), u.getCreatedAt());
        }).toList();
        return PageResult.of(records, result.getTotal(), page, size);
    }

    @Transactional(rollbackFor = Exception.class)
    public IdView create(UserCreateRequest request) {
        Long deptId = Ids.parse(request.deptId(), "deptId");
        deptService.requireDept(deptId);
        deptService.requireInScope(deptId);
        List<Long> roleIds = parseIds(request.roleIds());
        checkAdminGrant(Set.of(), rolesByIds(roleIds));
        SysUser user = provisioner.create(new AccountProvisioner.NewAccount(TenantContext.require(), deptId,
                request.username(), request.nickname(), request.email(), request.password(), roleIds));
        return new IdView(String.valueOf(user.getId()));
    }

    @Transactional(rollbackFor = Exception.class)
    public void edit(Long userId, UserEditRequest request) {
        SysUser user = requireInScope(userId);
        boolean deptChanged = false;
        boolean renamed = false;
        if (StringUtils.hasText(request.nickname()) && !request.nickname().strip().equals(user.getNickname())) {
            user.setNickname(request.nickname().strip());
            renamed = true;
        }
        if (request.email() != null) {
            user.setEmail(request.email().isBlank() ? null : request.email().strip());
        }
        if (StringUtils.hasText(request.deptId())) {
            Long deptId = Ids.parse(request.deptId(), "deptId");
            if (!deptId.equals(user.getDeptId())) {
                deptService.requireDept(deptId);
                deptService.requireInScope(deptId);
                user.setDeptId(deptId);
                deptChanged = true;
            }
        }
        boolean disabled = false;
        if (request.status() != null && !request.status().equals(user.getStatus())) {
            if (request.status() == 0) {
                if (userId.equals(UserContext.requireUserId())) {
                    throw BizException.forbidden("不能停用自己的账号");
                }
                if (isTenantAdmin(userId)) {
                    requireOperatorIsAdmin("停用管理员账号");
                    requireNotLastAdmin(user);
                }
                disabled = true;
            }
            user.setStatus(request.status());
        }
        // 只更新这几列：updateById 会把读到的整行写回，覆盖并发修改——
        // 用户刚改的密码被旧哈希覆盖、刚被停用的账号被写回启用
        userMapper.update(null, Wrappers.<SysUser>lambdaUpdate()
                .set(SysUser::getNickname, user.getNickname())
                .set(SysUser::getEmail, user.getEmail())
                .set(SysUser::getDeptId, user.getDeptId())
                .set(SysUser::getStatus, user.getStatus())
                .eq(SysUser::getId, userId));
        if (renamed) {
            directoryEvents.userRenamed(user);
        }
        if (disabled) {
            tokenRevoker.revokeAll(userId);
        }
        if (deptChanged || disabled) {
            // 部门变了，"本部门及以下"的展开结果就变了；只影响他一个人的快照
            authorizationService.evictUser(userId);
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void assignRoles(Long userId, List<String> roleIdStrings) {
        SysUser user = requireInScope(userId);
        List<SysRole> current = roleMapper.selectRolesOfUser(userId);
        List<SysRole> target = rolesByIds(parseIds(roleIdStrings));
        checkAdminGrant(codes(current), target);
        boolean losesAdmin = codes(current).contains(SysRole.TENANT_ADMIN) && !codes(target).contains(SysRole.TENANT_ADMIN);
        if (losesAdmin) {
            requireNotLastAdmin(user);
        }
        provisioner.assignRoles(user, target.stream().map(SysRole::getId).toList());
        authorizationService.evictUser(userId);
    }

    /** 两项都按整体覆盖：null 表示不限。 */
    public void adjustQuota(Long userId, QuotaRequest request) {
        requireInScope(userId);
        quotaService.updateLimit(userId, request.monthlyTokenLimit());
        quotaService.updateStorageLimit(userId, request.storageLimitBytes());
    }

    @Transactional(rollbackFor = Exception.class)
    public void resetPassword(Long userId, String password) {
        SysUser user = requireInScope(userId);
        if (isTenantAdmin(userId) && !userId.equals(UserContext.requireUserId())) {
            requireOperatorIsAdmin("重置管理员的密码");
        }
        userMapper.update(null, Wrappers.<SysUser>lambdaUpdate()
                .set(SysUser::getPasswordHash, passwordEncoder.encode(password))
                .eq(SysUser::getId, userId));
        tokenRevoker.revokeAll(userId);
    }

    // ------------------------------------------------------------------ 规则

    /** 目标成员必须在操作人的数据范围内。 */
    SysUser requireInScope(Long userId) {
        SysUser user = userMapper.selectById(userId);
        if (user == null) {
            throw BizException.notFound("用户不存在");
        }
        if (!authorizationService.dataScope().covers(user.getDeptId(), user.getId())) {
            throw BizException.forbidden("该成员不在你的管理范围内");
        }
        return user;
    }

    /**
     * 授予或摘除 TENANT_ADMIN 必须由管理员操作：普通的"分配角色"权限不足以把别人（或自己）提升为管理员。
     */
    void checkAdminGrant(Set<String> currentCodes, Collection<SysRole> target) {
        boolean hadAdmin = currentCodes.contains(SysRole.TENANT_ADMIN);
        boolean willHaveAdmin = target.stream().anyMatch(r -> SysRole.TENANT_ADMIN.equals(r.getCode()));
        if (hadAdmin != willHaveAdmin) {
            requireOperatorIsAdmin(willHaveAdmin ? "授予租户管理员角色" : "摘除租户管理员角色");
        }
    }

    static boolean operatorIsAdmin(AuthorizationDto operator) {
        return operator.superAdmin() || operator.roles().contains(SysRole.TENANT_ADMIN);
    }

    private void requireOperatorIsAdmin(String action) {
        if (!operatorIsAdmin(authorizationService.current())) {
            throw BizException.forbidden("只有租户管理员可以" + action);
        }
    }

    private void requireNotLastAdmin(SysUser user) {
        // 先锁租户行再计数：两个管理员同时互相停用时各自都看到"还有另一个管理员"，合起来一个不剩
        tenantMapper.lockForUpdate(user.getTenantId());
        if (userMapper.countOtherActiveTenantAdmins(user.getTenantId(), user.getId()) == 0) {
            throw BizException.forbidden("这是企业里最后一个管理员，不能停用或摘除管理员角色");
        }
    }

    private boolean isTenantAdmin(Long userId) {
        return codes(roleMapper.selectRolesOfUser(userId)).contains(SysRole.TENANT_ADMIN);
    }

    private List<SysRole> rolesByIds(List<Long> roleIds) {
        if (roleIds.isEmpty()) {
            return List.of();
        }
        List<SysRole> roles = roleMapper.selectList(Wrappers.<SysRole>lambdaQuery().in(SysRole::getId, roleIds));
        if (roles.size() != roleIds.size()) {
            throw BizException.badRequest("包含不存在或不属于本企业的角色");
        }
        return roles;
    }

    private static Set<String> codes(Collection<SysRole> roles) {
        return roles.stream().map(SysRole::getCode).collect(Collectors.toSet());
    }

    private static List<Long> parseIds(List<String> ids) {
        return ids == null ? List.of() : ids.stream().map(id -> Ids.parse(id, "roleId")).distinct().toList();
    }
}
