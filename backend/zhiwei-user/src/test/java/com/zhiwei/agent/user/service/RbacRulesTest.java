package com.zhiwei.agent.user.service;

import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.user.dto.SystemDtos.MenuNode;
import com.zhiwei.agent.user.entity.SysDept;
import com.zhiwei.agent.user.entity.SysMenu;
import com.zhiwei.agent.user.entity.SysTenant;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 组织树、角色授权、导航菜单的纯规则测试（不需要数据库）。
 */
class RbacRulesTest {

    // ------------------------------------------------------------------ 部门树

    @Test
    void childAncestorsAppendsParent() {
        assertThat(DeptService.childAncestors(dept(2003L, "0,2001"))).isEqualTo("0,2001,2003");
    }

    @Test
    void cannotMoveDeptUnderItsOwnSubtree() {
        // 前端组(2004) 的祖先里有研发中心(2003)：把 2003 移到 2004 下会形成环
        assertThat(DeptService.isSelfOrDescendant(dept(2004L, "0,2001,2003"), 2003L)).isTrue();
        assertThat(DeptService.isSelfOrDescendant(dept(2003L, "0,2001"), 2003L)).isTrue();
        // 销售部(2006) 与研发中心平级，可以移过去
        assertThat(DeptService.isSelfOrDescendant(dept(2006L, "0,2001"), 2003L)).isFalse();
        // 前缀相同但不是同一个 ID：2003 不应匹配 20031
        assertThat(DeptService.isSelfOrDescendant(dept(9L, "0,20031"), 2003L)).isFalse();
    }

    // ------------------------------------------------------------------ 角色授权

    private static final Map<Long, SysMenu> MENUS = List.of(
            menu(200L, 0L, "D", null, "CONSOLE"),
            menu(204L, 200L, "M", "system:role:view", "CONSOLE"),
            menu(20404L, 204L, "B", "system:role:assign-menu", "CONSOLE"),
            menu(301L, 300L, "M", "platform:tenant:view", "PLATFORM")
    ).stream().collect(Collectors.toMap(SysMenu::getId, Function.identity()));

    @Test
    void enterpriseRolesCannotGetPlatformMenus() {
        // 即使操作人自己有这个权限码（例如手工改库残留），普通企业的角色也不能分配平台管理菜单
        assertThatThrownBy(() -> RoleService.checkGrantable(List.of(301L), tenant(2L), MENUS,
                operator(true, "platform:tenant:view")))
                .isInstanceOf(BizException.class).hasMessageContaining("平台运营功能");
    }

    @Test
    void platformTenantCanGrantPlatformMenus() {
        assertThatCode(() -> RoleService.checkGrantable(List.of(301L), tenant(SysTenant.PLATFORM_ID), MENUS,
                operator(true)))
                .doesNotThrowAnyException();
    }

    @Test
    void cannotGrantPermissionOperatorDoesNotHave() {
        assertThatThrownBy(() -> RoleService.checkGrantable(List.of(200L, 204L, 20404L), tenant(2L),
                MENUS, operator(false, "system:role:view")))
                .isInstanceOf(BizException.class).hasMessageContaining("不能授予自己没有的权限");
        assertThatCode(() -> RoleService.checkGrantable(List.of(200L, 204L), tenant(2L),
                MENUS, operator(false, "system:role:view")))
                .doesNotThrowAnyException();
    }

    @Test
    void superAdminCanGrantAnyEnterpriseMenu() {
        assertThatCode(() -> RoleService.checkGrantable(List.of(200L, 204L, 20404L), tenant(2L),
                MENUS, operator(true)))
                .doesNotThrowAnyException();
    }

    @Test
    void enterpriseCanUseEverythingExceptPlatformMenus() {
        assertThat(MENUS.values().stream().filter(tenant(2L)::canUse).map(SysMenu::getId))
                .containsExactlyInAnyOrder(200L, 204L, 20404L);
        assertThat(MENUS.values().stream().filter(tenant(SysTenant.PLATFORM_ID)::canUse)).hasSize(4);
    }

    @Test
    void onlyTenantAdminsCountAsAdminOperators() {
        assertThat(SystemUserService.operatorIsAdmin(operator(false))).isFalse();
        assertThat(SystemUserService.operatorIsAdmin(new AuthorizationDto(1L, 2L, 2001L, false,
                List.of("TENANT_ADMIN"), Set.of(), "ALL", true, List.of(), List.of(), List.of(), 3, 0))).isTrue();
        assertThat(SystemUserService.operatorIsAdmin(operator(true))).isTrue();
    }

    // ------------------------------------------------------------------ 导航菜单

    @Test
    void navigationAddsParentDirsDropsButtonsAndEmptyDirs() {
        List<SysMenu> all = List.of(
                menu(100L, 0L, "D", null, "WORKSPACE"),
                menu(103L, 100L, "M", "knowledge:base:view", "WORKSPACE"),
                menu(10301L, 103L, "B", "knowledge:base:create", "WORKSPACE"),
                menu(200L, 0L, "D", null, "CONSOLE"),
                menu(206L, 200L, "M", "console:document:view", "CONSOLE"));
        // 用户只拥有知识库菜单和它的按钮，没有勾目录；控制台目录下没有任何菜单
        List<SysMenu> owned = List.of(all.get(1), all.get(2), all.get(3));

        List<MenuNode> nav = AuthMeService.navigation(all, owned);

        assertThat(nav).hasSize(1);
        assertThat(nav.get(0).id()).isEqualTo("100");
        assertThat(nav.get(0).children()).extracting(MenuNode::id).containsExactly("103");
        assertThat(nav.get(0).children().get(0).children()).isEmpty();
    }

    // ------------------------------------------------------------------ 工具

    private static AuthorizationDto operator(boolean superAdmin, String... permissions) {
        return new AuthorizationDto(1L, 2L, 2003L, superAdmin, List.of("DEPT_MANAGER"), Set.of(permissions),
                "DEPT_AND_CHILD", false, List.of(2003L), List.of(2001L, 2003L), List.of(), 2, 0);
    }

    private static SysTenant tenant(long id) {
        SysTenant tenant = new SysTenant();
        tenant.setId(id);
        return tenant;
    }

    private static SysDept dept(Long id, String ancestors) {
        SysDept dept = new SysDept();
        dept.setId(id);
        dept.setAncestors(ancestors);
        return dept;
    }

    private static SysMenu menu(Long id, Long parentId, String type, String perm, String scope) {
        SysMenu menu = new SysMenu();
        menu.setId(id);
        menu.setParentId(parentId);
        menu.setName("菜单" + id);
        menu.setType(type);
        menu.setPerm(perm);
        menu.setScope(scope);
        menu.setSort(0);
        menu.setVisible(1);
        menu.setStatus(1);
        return menu;
    }
}
