package com.zhiwei.agent.user.authz;

import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.common.enums.DataScope;
import com.zhiwei.agent.user.entity.SysDept;
import com.zhiwei.agent.user.entity.SysRole;
import com.zhiwei.agent.user.entity.SysTenant;
import com.zhiwei.agent.user.entity.SysUser;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * 授权快照的纯计算逻辑（不碰数据库），单独抽出来便于单元测试。
 * <p>
 * 规则：
 * <ul>
 *   <li>只有启用的角色参与计算；</li>
 *   <li>可见密级取各角色"最高可见密级"的最大值；没有任何角色时只能看公开文档（1）；</li>
 *   <li>平台超级管理员 = 平台租户（ID 1）中持有 TENANT_ADMIN 的用户：拥有全部启用菜单的权限、数据范围 ALL；</li>
 *   <li>功能权限 = 调用方已经算好的"角色菜单并集"的权限码（非平台租户已排除平台管理菜单）；</li>
 *   <li>数据范围取各角色的并集：任一角色为 ALL 即全租户；DEPT_AND_CHILD 展开为本部门整棵子树；
 *       DEPT 为本部门；CUSTOM 为角色勾选的部门；SELF 不增加部门（本人数据始终可见）。</li>
 * </ul>
 */
public final class AuthorizationAssembler {

    /** 展示用的"最宽数据范围"排序：越靠前越宽。 */
    private static final List<DataScope> WIDTH_ORDER =
            List.of(DataScope.ALL, DataScope.DEPT_AND_CHILD, DataScope.CUSTOM, DataScope.DEPT, DataScope.SELF);

    private AuthorizationAssembler() {
    }

    /**
     * @param user          账号
     * @param tenant        账号所属租户
     * @param roles         账号持有的角色（含停用的，内部过滤）
     * @param permissions   角色菜单并集的权限码；超级管理员时传全部启用菜单的权限码
     * @param subtreeOf     部门 ID → 该部门整棵子树的部门 ID（含自身）
     * @param customDeptsOf 角色 ID → 角色勾选的部门 ID
     * @param deptPath      本部门的祖先链（根 → 本部门），账号没有部门时为空
     */
    public static AuthorizationDto assemble(SysUser user,
                                            SysTenant tenant,
                                            List<SysRole> roles,
                                            Collection<String> permissions,
                                            Function<Long, Collection<Long>> subtreeOf,
                                            Map<Long, ? extends Collection<Long>> customDeptsOf,
                                            List<SysDept> deptPath) {
        List<SysRole> enabled = roles.stream().filter(SysRole::isEnabled).toList();
        boolean superAdmin = isSuperAdmin(tenant, enabled);
        List<String> roleCodes = enabled.stream().map(SysRole::getCode).toList();

        boolean allData = superAdmin;
        Set<Long> scopeDepts = new TreeSet<>();
        DataScope widest = DataScope.SELF;
        for (SysRole role : enabled) {
            DataScope scope = DataScope.of(role.getDataScope());
            if (WIDTH_ORDER.indexOf(scope) < WIDTH_ORDER.indexOf(widest)) {
                widest = scope;
            }
            switch (scope) {
                case ALL -> allData = true;
                case DEPT_AND_CHILD -> {
                    if (user.getDeptId() != null) {
                        scopeDepts.addAll(subtreeOf.apply(user.getDeptId()));
                    }
                }
                case DEPT -> {
                    if (user.getDeptId() != null) {
                        scopeDepts.add(user.getDeptId());
                    }
                }
                case CUSTOM -> {
                    Collection<Long> custom = customDeptsOf.get(role.getId());
                    if (custom != null) {
                        scopeDepts.addAll(custom);
                    }
                }
                case SELF -> {
                    // 本人数据始终可见，不需要额外部门
                }
            }
        }
        if (superAdmin) {
            widest = DataScope.ALL;
        }

        int maxLevel = superAdmin ? 3 : enabled.stream()
                .mapToInt(r -> r.getMaxSecurityLevel() == null ? 2 : r.getMaxSecurityLevel())
                .max().orElse(1);
        List<Long> pathIds = deptPath.stream().map(SysDept::getId).toList();
        List<String> chain = deptPath.stream().map(SysDept::getName).toList();
        return new AuthorizationDto(
                user.getId(),
                user.getTenantId(),
                user.getDeptId(),
                superAdmin,
                roleCodes,
                new LinkedHashSet<>(new TreeSet<>(permissions)),
                widest.name(),
                allData,
                allData ? List.of() : new ArrayList<>(scopeDepts),
                pathIds,
                chain,
                maxLevel,
                0L);
    }

    /** 平台租户中持有启用的 TENANT_ADMIN 角色。 */
    public static boolean isSuperAdmin(SysTenant tenant, List<SysRole> enabledRoles) {
        return tenant != null && tenant.isPlatform()
                && enabledRoles.stream().anyMatch(r -> SysRole.TENANT_ADMIN.equals(r.getCode()));
    }

    /**
     * 解析祖先路径（如 "0,2001,2003"）为部门 ID 列表，去掉根占位 0，再追加部门自身。
     */
    public static List<Long> pathIdsOf(SysDept dept) {
        List<Long> ids = new ArrayList<>();
        if (dept == null) {
            return ids;
        }
        if (dept.getAncestors() != null) {
            for (String part : dept.getAncestors().split(",")) {
                String trimmed = part.strip();
                if (!trimmed.isEmpty() && !"0".equals(trimmed)) {
                    ids.add(Long.valueOf(trimmed));
                }
            }
        }
        ids.add(dept.getId());
        return ids;
    }

    /** 按给定 ID 顺序排列部门（selectBatchIds 不保证顺序）。 */
    public static List<SysDept> orderBy(List<Long> ids, Collection<SysDept> depts) {
        return depts.stream()
                .filter(d -> ids.contains(d.getId()))
                .sorted(Comparator.comparingInt(d -> ids.indexOf(d.getId())))
                .toList();
    }
}
