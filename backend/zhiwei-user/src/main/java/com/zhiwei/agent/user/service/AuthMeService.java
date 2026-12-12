package com.zhiwei.agent.user.service;

import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.common.context.UserContext;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.common.security.AuthorizationService;
import com.zhiwei.agent.user.dto.SystemDtos.MeView;
import com.zhiwei.agent.user.dto.SystemDtos.MenuNode;
import com.zhiwei.agent.user.dto.SystemDtos.RoleBrief;
import com.zhiwei.agent.user.dto.SystemDtos.TenantBrief;
import com.zhiwei.agent.user.dto.SystemDtos.UserBrief;
import com.zhiwei.agent.user.entity.SysMenu;
import com.zhiwei.agent.user.entity.SysRole;
import com.zhiwei.agent.user.entity.SysTenant;
import com.zhiwei.agent.user.entity.SysUser;
import com.zhiwei.agent.user.mapper.SysMenuMapper;
import com.zhiwei.agent.user.mapper.SysRoleMapper;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 前端启动时拉取的"我是谁、能看什么、能做什么"。
 * <p>
 * 权限码与数据范围直接取授权快照（与各服务做校验用的是同一份数据，前后端不会不一致）；
 * 导航菜单另外组装：只要目录 D 与菜单 M、可见且启用；用户拥有某个菜单时自动带上它的上级目录，
 * 没有任何可见子菜单的目录不返回，导航里不会出现点开是空的分组。
 */
@Service
public class AuthMeService {

    private final AuthorizationService authorizationService;
    private final UserService userService;
    private final TenantService tenantService;
    private final SysRoleMapper roleMapper;
    private final SysMenuMapper menuMapper;
    private final MenuService menuService;

    public AuthMeService(AuthorizationService authorizationService, UserService userService,
                         TenantService tenantService, SysRoleMapper roleMapper, SysMenuMapper menuMapper,
                         MenuService menuService) {
        this.authorizationService = authorizationService;
        this.userService = userService;
        this.tenantService = tenantService;
        this.roleMapper = roleMapper;
        this.menuMapper = menuMapper;
        this.menuService = menuService;
    }

    public MeView me() {
        LoginUser login = UserContext.require();
        AuthorizationDto authz = authorizationService.current();
        SysUser user = userService.requireUser(login.id());
        SysTenant tenant = tenantService.requireTenant(user.getTenantId());

        List<RoleBrief> roles = roleMapper.selectRolesOfUser(user.getId()).stream()
                .filter(SysRole::isEnabled)
                .map(r -> new RoleBrief(String.valueOf(r.getId()), r.getCode(), r.getName()))
                .toList();

        List<SysMenu> all = menuService.allMenus();
        List<SysMenu> owned = authz.superAdmin()
                ? all.stream().filter(SysMenu::isEnabled).toList()
                : menuMapper.selectGrantedMenus(user.getId(), tenant.isPlatform());

        return new MeView(
                new UserBrief(String.valueOf(user.getId()), user.getUsername(), user.getNickname(), user.getEmail(),
                        String.valueOf(user.getTenantId()),
                        user.getDeptId() == null ? null : String.valueOf(user.getDeptId())),
                new TenantBrief(String.valueOf(tenant.getId()), tenant.getCode(), tenant.getName(),
                        tenant.getExpireAt()),
                authz.deptChain(),
                roles,
                authz.superAdmin(),
                authz.dataScope(),
                authz.superAdmin() ? 3 : authz.maxSecurityLevel(),
                authz.permissions(),
                navigation(all, owned));
    }

    /** 组装导航树：拥有的菜单 + 它们的上级目录，只保留可见、启用的 D / M，并剪掉空目录。 */
    static List<MenuNode> navigation(List<SysMenu> all, List<SysMenu> owned) {
        Map<Long, SysMenu> byId = all.stream().collect(Collectors.toMap(SysMenu::getId, Function.identity()));
        Set<Long> include = new HashSet<>();
        for (SysMenu menu : owned) {
            if (!SysMenu.TYPE_MENU.equals(menu.getType())) {
                continue;
            }
            SysMenu cursor = byId.get(menu.getId());
            while (cursor != null && include.add(cursor.getId())) {
                cursor = byId.get(cursor.getParentId());
            }
        }
        List<MenuNode> tree = MenuService.buildTree(all, m -> include.contains(m.getId())
                && !SysMenu.TYPE_BUTTON.equals(m.getType())
                && m.isEnabled()
                && (m.getVisible() == null || m.getVisible() == 1));
        return prune(tree);
    }

    private static List<MenuNode> prune(List<MenuNode> nodes) {
        List<MenuNode> kept = new ArrayList<>();
        for (MenuNode node : nodes) {
            List<MenuNode> children = prune(node.children());
            if (SysMenu.TYPE_DIR.equals(node.type()) && children.isEmpty()) {
                continue;
            }
            kept.add(new MenuNode(node.id(), node.parentId(), node.name(), node.type(), node.path(), node.icon(),
                    node.perm(), node.scope(), node.sort(), node.visible(), node.status(), children));
        }
        return kept;
    }
}
