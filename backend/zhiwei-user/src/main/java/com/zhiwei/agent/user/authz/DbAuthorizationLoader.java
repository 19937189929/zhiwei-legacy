package com.zhiwei.agent.user.authz;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.security.AuthorizationLoader;
import com.zhiwei.agent.user.entity.SysDept;
import com.zhiwei.agent.user.entity.SysMenu;
import com.zhiwei.agent.user.entity.SysRole;
import com.zhiwei.agent.user.entity.SysRoleDept;
import com.zhiwei.agent.user.entity.SysTenant;
import com.zhiwei.agent.user.entity.SysUser;
import com.zhiwei.agent.user.mapper.SysDeptMapper;
import com.zhiwei.agent.user.mapper.SysMenuMapper;
import com.zhiwei.agent.user.mapper.SysRoleDeptMapper;
import com.zhiwei.agent.user.mapper.SysRoleMapper;
import com.zhiwei.agent.user.mapper.SysTenantMapper;
import com.zhiwei.agent.user.mapper.SysUserMapper;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 账号服务本地的授权快照加载器：直接查库，覆盖 common-security 默认的 Feign 实现（账号服务不经 Feign 调自己）。
 * 其他服务经 {@code GET /internal/users/{id}/authorization} 拿到的也是这里算出来的结果。
 * <p>
 * 先在系统上下文里按主键查到账号（不受当前线程租户影响），再切换到账号所属租户执行其余查询：
 * 即使调用方线程里带着别的租户，算出来的也一定是该账号自己租户内的角色与部门。
 */
@Component
public class DbAuthorizationLoader implements AuthorizationLoader {

    private final SysUserMapper userMapper;
    private final SysTenantMapper tenantMapper;
    private final SysRoleMapper roleMapper;
    private final SysMenuMapper menuMapper;
    private final SysDeptMapper deptMapper;
    private final SysRoleDeptMapper roleDeptMapper;

    public DbAuthorizationLoader(SysUserMapper userMapper, SysTenantMapper tenantMapper, SysRoleMapper roleMapper,
                                 SysMenuMapper menuMapper, SysDeptMapper deptMapper,
                                 SysRoleDeptMapper roleDeptMapper) {
        this.userMapper = userMapper;
        this.tenantMapper = tenantMapper;
        this.roleMapper = roleMapper;
        this.menuMapper = menuMapper;
        this.deptMapper = deptMapper;
        this.roleDeptMapper = roleDeptMapper;
    }

    @Override
    public AuthorizationDto load(Long userId) {
        SysUser user = TenantContext.ignore(() -> userMapper.selectById(userId));
        if (user == null || user.getStatus() == null || user.getStatus() == 0) {
            return null;
        }
        return TenantContext.callAs(user.getTenantId(), () -> assemble(user));
    }

    private AuthorizationDto assemble(SysUser user) {
        SysTenant tenant = tenantMapper.selectById(user.getTenantId());
        if (tenant == null) {
            return null;
        }
        List<SysRole> roles = roleMapper.selectRolesOfUser(user.getId());
        List<SysRole> enabled = roles.stream().filter(SysRole::isEnabled).toList();
        boolean superAdmin = AuthorizationAssembler.isSuperAdmin(tenant, enabled);

        List<SysMenu> menus = superAdmin
                ? menuMapper.selectList(Wrappers.<SysMenu>lambdaQuery().eq(SysMenu::getStatus, 1))
                : menuMapper.selectGrantedMenus(user.getId(), tenant.isPlatform());
        List<String> permissions = menus.stream()
                .map(SysMenu::getPerm)
                .filter(Objects::nonNull)
                .filter(p -> !p.isBlank())
                .distinct()
                .toList();

        List<Long> customRoleIds = enabled.stream()
                .filter(r -> "CUSTOM".equalsIgnoreCase(r.getDataScope()))
                .map(SysRole::getId)
                .toList();
        Map<Long, List<Long>> customDepts = customRoleIds.isEmpty() ? Map.of()
                : roleDeptMapper.selectList(Wrappers.<SysRoleDept>lambdaQuery()
                        .in(SysRoleDept::getRoleId, customRoleIds)).stream()
                .collect(Collectors.groupingBy(SysRoleDept::getRoleId,
                        Collectors.mapping(SysRoleDept::getDeptId, Collectors.toList())));

        List<SysDept> path = List.of();
        if (user.getDeptId() != null) {
            SysDept dept = deptMapper.selectById(user.getDeptId());
            List<Long> pathIds = AuthorizationAssembler.pathIdsOf(dept);
            if (!pathIds.isEmpty()) {
                path = AuthorizationAssembler.orderBy(pathIds, deptMapper.selectBatchIds(pathIds));
            }
        }
        return AuthorizationAssembler.assemble(user, tenant, roles, permissions,
                this::subtree, customDepts, path);
    }

    private Collection<Long> subtree(Long deptId) {
        return deptMapper.selectSubtreeIds(List.of(deptId));
    }
}
