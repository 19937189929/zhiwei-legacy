package com.zhiwei.agent.user.authz;

import com.zhiwei.agent.common.enums.DataScope;
import com.zhiwei.agent.user.entity.SysMenu;
import com.zhiwei.agent.user.entity.SysRole;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 内置角色模板。开通租户时按模板生成 4 个角色，角色菜单 = 模板 ∩ 租户可用菜单（{@link com.zhiwei.agent.user.entity.SysTenant#canUse}）。
 * 与 deploy/mysql/upgrade/003-tenant-rbac.sql 第 6 节的种子、009-remove-packages.sql 的补齐规则保持一致。
 */
public enum RoleTemplate {

    TENANT_ADMIN(SysRole.TENANT_ADMIN, "租户管理员", DataScope.ALL, 1, m -> true),
    DEPT_MANAGER(SysRole.DEPT_MANAGER, "部门负责人", DataScope.DEPT_AND_CHILD, 2,
            m -> (isWorkspace(m) && m.getId() != 10308L)
                    || Set.of(200L, 201L, 202L, 203L, 20302L, 20303L, 206L, 208L, 207L, 20701L, 212L, 21201L)
                    .contains(m.getId())),
    KNOWLEDGE_ADMIN(SysRole.KNOWLEDGE_ADMIN, "知识管理员", DataScope.ALL, 3,
            m -> isWorkspace(m) || Set.of(200L, 206L, 20601L, 208L, 20801L, 212L, 21201L, 213L, 21301L)
                    .contains(m.getId())),
    MEMBER(SysRole.MEMBER, "普通成员", DataScope.SELF, 4,
            // 10304 共享知识库、10308 设置密级：普通成员默认没有
            m -> isWorkspace(m) && m.getId() != 10304L && m.getId() != 10308L);

    private final String code;
    private final String label;
    private final DataScope dataScope;
    private final int sort;
    private final Predicate<SysMenu> includes;

    RoleTemplate(String code, String label, DataScope dataScope, int sort, Predicate<SysMenu> includes) {
        this.code = code;
        this.label = label;
        this.dataScope = dataScope;
        this.sort = sort;
        this.includes = includes;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    /** 内置角色的可见密级：租户管理员、知识管理员到机密，其余到内部。 */
    public int maxSecurityLevel() {
        return this == TENANT_ADMIN || this == KNOWLEDGE_ADMIN ? 3 : 2;
    }

    public DataScope dataScope() {
        return dataScope;
    }

    public int sort() {
        return sort;
    }

    /** 从租户可用菜单中挑出本模板包含的菜单 ID。 */
    public List<Long> menuIdsWithin(Collection<SysMenu> available) {
        return available.stream().filter(includes).map(SysMenu::getId).toList();
    }

    private static boolean isWorkspace(SysMenu menu) {
        return "WORKSPACE".equals(menu.getScope());
    }
}
