package com.zhiwei.agent.user.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.security.AuthorizationService;
import com.zhiwei.agent.user.dto.SystemDtos.MenuNode;
import com.zhiwei.agent.user.dto.SystemDtos.MenuUpdateRequest;
import com.zhiwei.agent.user.entity.SysMenu;
import com.zhiwei.agent.user.entity.SysTenant;
import com.zhiwei.agent.user.mapper.SysMenuMapper;
import com.zhiwei.agent.user.mapper.SysTenantMapper;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * 菜单（平台级配置）。
 * <p>
 * 菜单是全平台统一定义的：改名、调整排序对所有租户生效；停用一个菜单后任何角色都不再拥有它。
 * 每个租户能用哪些菜单由 {@link SysTenant#canUse} 决定：平台运营方可以用全部，其他企业可以用「平台管理」以外的全部。
 */
@Service
public class MenuService {

    private final SysMenuMapper menuMapper;
    private final SysTenantMapper tenantMapper;
    private final AuthorizationService authorizationService;

    public MenuService(SysMenuMapper menuMapper, SysTenantMapper tenantMapper,
                       AuthorizationService authorizationService) {
        this.menuMapper = menuMapper;
        this.tenantMapper = tenantMapper;
        this.authorizationService = authorizationService;
    }

    /** 全部菜单（含停用、含按钮），按排序。 */
    public List<SysMenu> allMenus() {
        return menuMapper.selectList(Wrappers.<SysMenu>lambdaQuery()
                .orderByAsc(SysMenu::getSort).orderByAsc(SysMenu::getId));
    }

    /** 租户能使用的菜单（含停用、含按钮）。 */
    public List<SysMenu> availableMenus(SysTenant tenant) {
        return allMenus().stream().filter(tenant::canUse).toList();
    }

    /** 菜单管理页的完整树：本租户能使用的全部菜单。 */
    public List<MenuNode> menuTree(SysTenant tenant) {
        return buildTree(availableMenus(tenant), m -> true);
    }

    /** 修改菜单展示属性。停用 / 恢复会改变所有租户的权限，因此让所有租户的授权快照失效。 */
    public void updateMenu(Long menuId, MenuUpdateRequest request) {
        SysMenu menu = menuMapper.selectById(menuId);
        if (menu == null) {
            throw BizException.notFound("菜单不存在");
        }
        if (StringUtils.hasText(request.name())) {
            menu.setName(request.name().strip());
        }
        if (request.icon() != null) {
            menu.setIcon(request.icon().strip());
        }
        if (request.sort() != null) {
            menu.setSort(request.sort());
        }
        if (request.visible() != null) {
            menu.setVisible(request.visible());
        }
        boolean statusChanged = request.status() != null && !request.status().equals(menu.getStatus());
        if (request.status() != null) {
            menu.setStatus(request.status());
        }
        menu.setUpdatedAt(null);
        menuMapper.updateById(menu);
        if (statusChanged || request.visible() != null) {
            tenantMapper.selectList(null).forEach(t -> authorizationService.bumpTenant(t.getId()));
        }
    }

    /**
     * 补齐上级：勾选了按钮就带上菜单和目录。并校验菜单 ID 都存在。
     */
    public Set<Long> withAncestors(Collection<Long> menuIds) {
        Map<Long, SysMenu> all = allMenus().stream().collect(Collectors.toMap(SysMenu::getId, m -> m));
        Set<Long> result = new HashSet<>();
        for (Long id : menuIds) {
            SysMenu menu = all.get(id);
            if (menu == null) {
                throw BizException.badRequest("菜单不存在：" + id);
            }
            while (menu != null && result.add(menu.getId())) {
                menu = all.get(menu.getParentId());
            }
        }
        return result;
    }

    /**
     * 把扁平菜单组装成树。
     *
     * @param keep 过滤条件；被过滤掉的节点连同其子树都不出现
     */
    public static List<MenuNode> buildTree(Collection<SysMenu> menus, Predicate<SysMenu> keep) {
        Map<Long, List<SysMenu>> byParent = menus.stream().filter(keep)
                .sorted(Comparator.comparing((SysMenu m) -> m.getSort() == null ? 0 : m.getSort())
                        .thenComparing(SysMenu::getId))
                .collect(Collectors.groupingBy(SysMenu::getParentId, LinkedHashMap::new, Collectors.toList()));
        return children(0L, byParent);
    }

    private static List<MenuNode> children(Long parentId, Map<Long, List<SysMenu>> byParent) {
        List<MenuNode> nodes = new ArrayList<>();
        for (SysMenu m : byParent.getOrDefault(parentId, List.of())) {
            nodes.add(new MenuNode(String.valueOf(m.getId()), String.valueOf(m.getParentId()), m.getName(),
                    m.getType(), m.getPath(), m.getIcon(), m.getPerm(), m.getScope(),
                    m.getSort() == null ? 0 : m.getSort(), m.getVisible() == null ? 1 : m.getVisible(),
                    m.getStatus() == null ? 1 : m.getStatus(), children(m.getId(), byParent)));
        }
        return nodes;
    }
}
