package com.zhiwei.agent.user.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.enums.DataScope;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.common.security.AuthorizationService;
import com.zhiwei.agent.common.util.Ids;
import com.zhiwei.agent.user.dto.SystemDtos.IdView;
import com.zhiwei.agent.user.dto.SystemDtos.RoleDetail;
import com.zhiwei.agent.user.dto.SystemDtos.RoleRequest;
import com.zhiwei.agent.user.dto.SystemDtos.RoleView;
import com.zhiwei.agent.user.entity.SysDept;
import com.zhiwei.agent.user.entity.SysMenu;
import com.zhiwei.agent.user.entity.SysRole;
import com.zhiwei.agent.user.entity.SysRoleDept;
import com.zhiwei.agent.user.entity.SysRoleMenu;
import com.zhiwei.agent.user.entity.SysTenant;
import com.zhiwei.agent.user.entity.SysUserRole;
import com.zhiwei.agent.user.mapper.SysDeptMapper;
import com.zhiwei.agent.user.mapper.SysRoleDeptMapper;
import com.zhiwei.agent.user.mapper.SysRoleMapper;
import com.zhiwei.agent.user.mapper.SysRoleMenuMapper;
import com.zhiwei.agent.user.mapper.SysUserRoleMapper;
import com.zhiwei.agent.user.mapper.row.RoleRow;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 角色管理：功能权限（角色菜单）+ 数据权限（数据范围）。
 * <p>
 * 防越权的三条规则：
 * <ol>
 *   <li>「平台管理」菜单只能分配给平台运营方的角色（平台超级管理员在别的企业里也不行）；</li>
 *   <li>非超级管理员只能授予自己拥有的权限码——否则一个只有"分配权限"按钮的人可以给自己的角色加上任何权限；</li>
 *   <li>内置角色不能删除、编码不能改；还有成员的角色不能删除。</li>
 * </ol>
 * 任何改动都让本租户的授权快照失效（INCR 版本号），已登录用户下一次请求就按新权限判断。
 */
@Service
public class RoleService {

    private final SysRoleMapper roleMapper;
    private final SysRoleMenuMapper roleMenuMapper;
    private final SysRoleDeptMapper roleDeptMapper;
    private final SysUserRoleMapper userRoleMapper;
    private final SysDeptMapper deptMapper;
    private final MenuService menuService;
    private final TenantService tenantService;
    private final AuthorizationService authorizationService;

    public RoleService(SysRoleMapper roleMapper, SysRoleMenuMapper roleMenuMapper, SysRoleDeptMapper roleDeptMapper,
                       SysUserRoleMapper userRoleMapper, SysDeptMapper deptMapper,
                       MenuService menuService, TenantService tenantService,
                       AuthorizationService authorizationService) {
        this.roleMapper = roleMapper;
        this.roleMenuMapper = roleMenuMapper;
        this.roleDeptMapper = roleDeptMapper;
        this.userRoleMapper = userRoleMapper;
        this.deptMapper = deptMapper;
        this.menuService = menuService;
        this.tenantService = tenantService;
        this.authorizationService = authorizationService;
    }

    public List<RoleView> list() {
        return roleMapper.selectWithUserCount().stream().map(RoleService::toView).toList();
    }

    public RoleDetail detail(Long roleId) {
        SysRole role = requireRole(roleId);
        RoleRow row = roleMapper.selectWithUserCount().stream()
                .filter(r -> r.getId().equals(roleId)).findFirst().orElse(null);
        List<String> menuIds = roleMenuMapper.selectList(Wrappers.<SysRoleMenu>lambdaQuery()
                        .eq(SysRoleMenu::getRoleId, roleId)).stream()
                .map(rm -> String.valueOf(rm.getMenuId())).toList();
        List<String> deptIds = roleDeptMapper.selectList(Wrappers.<SysRoleDept>lambdaQuery()
                        .eq(SysRoleDept::getRoleId, roleId)).stream()
                .map(rd -> String.valueOf(rd.getDeptId())).toList();
        return new RoleDetail(String.valueOf(role.getId()), role.getCode(), role.getName(), role.getDataScope(),
                role.getMaxSecurityLevel() == null ? 2 : role.getMaxSecurityLevel(), role.isBuiltInRole(), role.getStatus() == null ? 1 : role.getStatus(),
                role.getSort() == null ? 0 : role.getSort(), role.getRemark(),
                row == null ? 0 : row.getUserCount(), menuIds, deptIds);
    }

    @Transactional(rollbackFor = Exception.class)
    public IdView create(RoleRequest request) {
        String code = request.code().strip().toUpperCase(Locale.ROOT);
        if (roleMapper.exists(Wrappers.<SysRole>lambdaQuery().eq(SysRole::getCode, code))) {
            throw new BizException(ErrorCode.CONFLICT, "角色编码已存在");
        }
        SysRole role = new SysRole();
        role.setCode(code);
        role.setBuiltIn(0);
        apply(role, request);
        roleMapper.insert(role);
        replaceCustomDepts(role, request.deptIds());
        authorizationService.bumpTenant(TenantContext.require());
        return new IdView(String.valueOf(role.getId()));
    }

    @Transactional(rollbackFor = Exception.class)
    public void update(Long roleId, RoleRequest request) {
        SysRole role = requireRole(roleId);
        String code = request.code().strip().toUpperCase(Locale.ROOT);
        if (!code.equals(role.getCode())) {
            if (role.isBuiltInRole()) {
                throw BizException.badRequest("内置角色的编码不能修改");
            }
            if (roleMapper.exists(Wrappers.<SysRole>lambdaQuery().eq(SysRole::getCode, code))) {
                throw new BizException(ErrorCode.CONFLICT, "角色编码已存在");
            }
            role.setCode(code);
        }
        if (SysRole.TENANT_ADMIN.equals(role.getCode())
                && (request.status() != null && request.status() == 0
                || !DataScope.ALL.name().equals(normalizeScope(request.dataScope())))) {
            throw BizException.badRequest("租户管理员角色必须启用且数据范围为全部");
        }
        apply(role, request);
        role.setUpdatedAt(null);
        roleMapper.updateById(role);
        replaceCustomDepts(role, request.deptIds());
        authorizationService.bumpTenant(TenantContext.require());
    }

    @Transactional(rollbackFor = Exception.class)
    public void delete(Long roleId) {
        SysRole role = requireRole(roleId);
        if (role.isBuiltInRole()) {
            throw new BizException(ErrorCode.CONFLICT, "内置角色不能删除");
        }
        if (userRoleMapper.exists(Wrappers.<SysUserRole>lambdaQuery().eq(SysUserRole::getRoleId, roleId))) {
            throw new BizException(ErrorCode.CONFLICT, "该角色仍有成员，请先移除成员的这个角色");
        }
        roleMapper.deleteById(roleId);
        roleMenuMapper.delete(Wrappers.<SysRoleMenu>lambdaQuery().eq(SysRoleMenu::getRoleId, roleId));
        roleDeptMapper.delete(Wrappers.<SysRoleDept>lambdaQuery().eq(SysRoleDept::getRoleId, roleId));
        authorizationService.bumpTenant(TenantContext.require());
    }

    /** 覆盖角色菜单。 */
    @Transactional(rollbackFor = Exception.class)
    public void assignMenus(Long roleId, List<String> menuIdStrings) {
        requireRole(roleId);
        Set<Long> menuIds = menuService.withAncestors(
                menuIdStrings.stream().map(id -> Ids.parse(id, "menuId")).toList());
        SysTenant tenant = tenantService.requireTenant(TenantContext.require());
        Map<Long, SysMenu> all = menuService.allMenus().stream()
                .collect(Collectors.toMap(SysMenu::getId, Function.identity()));
        checkGrantable(menuIds, tenant, all, authorizationService.current());
        roleMenuMapper.delete(Wrappers.<SysRoleMenu>lambdaQuery().eq(SysRoleMenu::getRoleId, roleId));
        for (Long menuId : menuIds) {
            roleMenuMapper.insert(new SysRoleMenu(roleId, menuId));
        }
        authorizationService.bumpTenant(TenantContext.require());
    }

    /**
     * 校验一组菜单能否授予：必须是本企业能使用的菜单（「平台管理」只属于平台运营方）；
     * 非超级管理员只能授予自己拥有的权限码（没有权限码的目录不受限）。
     */
    static void checkGrantable(Collection<Long> menuIds, SysTenant tenant, Map<Long, SysMenu> all,
                               AuthorizationDto operator) {
        for (Long menuId : menuIds) {
            if (!tenant.canUse(all.get(menuId))) {
                throw BizException.badRequest("「" + all.get(menuId).getName() + "」是平台运营功能，不能分配给企业角色");
            }
            String perm = all.get(menuId).getPerm();
            if (perm != null && !perm.isBlank() && !operator.has(perm)) {
                throw BizException.forbidden("不能授予自己没有的权限：" + all.get(menuId).getName());
            }
        }
    }

    public SysRole requireRole(Long roleId) {
        SysRole role = roleMapper.selectById(roleId);
        if (role == null) {
            throw BizException.notFound("角色不存在");
        }
        return role;
    }

    private void apply(SysRole role, RoleRequest request) {
        if (request.maxSecurityLevel() != null) {
            // 与"只能授予自己拥有的权限码"同理：不能让角色看到比自己更高密级的文档
            AuthorizationDto operator = authorizationService.current();
            if (!operator.superAdmin() && request.maxSecurityLevel() > operator.maxSecurityLevel()) {
                throw BizException.forbidden("不能把角色的可见密级设置得高于你自己的可见密级");
            }
            role.setMaxSecurityLevel(request.maxSecurityLevel());
        } else if (role.getMaxSecurityLevel() == null) {
            role.setMaxSecurityLevel(2);
        }
        role.setName(request.name().strip());
        role.setDataScope(normalizeScope(request.dataScope()));
        role.setStatus(request.status() == null ? 1 : request.status());
        role.setSort(request.sort() == null ? 0 : request.sort());
        role.setRemark(request.remark());
    }

    private static String normalizeScope(String value) {
        boolean known = Arrays.stream(DataScope.values()).anyMatch(s -> s.name().equalsIgnoreCase(value));
        if (!known) {
            throw BizException.badRequest("未知的数据范围：" + value);
        }
        return DataScope.of(value).name();
    }

    /** 自定义数据范围的部门：只有 CUSTOM 时保留，部门必须属于本租户（租户拦截器保证查不到别的租户的部门）。 */
    private void replaceCustomDepts(SysRole role, List<String> deptIdStrings) {
        roleDeptMapper.delete(Wrappers.<SysRoleDept>lambdaQuery().eq(SysRoleDept::getRoleId, role.getId()));
        if (!DataScope.CUSTOM.name().equals(role.getDataScope()) || deptIdStrings == null || deptIdStrings.isEmpty()) {
            return;
        }
        List<Long> deptIds = deptIdStrings.stream().map(id -> Ids.parse(id, "deptId")).distinct().toList();
        long found = deptMapper.selectCount(Wrappers.<SysDept>lambdaQuery().in(SysDept::getId, deptIds));
        if (found != deptIds.size()) {
            throw BizException.badRequest("包含不存在的部门");
        }
        deptIds.forEach(deptId -> roleDeptMapper.insert(new SysRoleDept(role.getId(), deptId)));
    }

    private static RoleView toView(RoleRow r) {
        return new RoleView(String.valueOf(r.getId()), r.getCode(), r.getName(), r.getDataScope(),
                r.getMaxSecurityLevel() == null ? 2 : r.getMaxSecurityLevel(), r.getBuiltIn() != null && r.getBuiltIn() == 1, r.getStatus() == null ? 1 : r.getStatus(),
                r.getSort() == null ? 0 : r.getSort(), r.getRemark(), r.getUserCount());
    }
}
