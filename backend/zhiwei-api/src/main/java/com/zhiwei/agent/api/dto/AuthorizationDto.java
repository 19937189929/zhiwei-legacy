package com.zhiwei.agent.api.dto;

import java.util.List;
import java.util.Set;

/**
 * 用户授权快照：功能权限（权限码）+ 数据权限（可见部门）。账号服务计算，其他服务经 Feign 获取并缓存到 Redis。
 * <p>
 * 计算规则：权限码 = 用户所有启用角色的菜单并集（停用菜单除外；非平台租户再排除「平台管理」菜单）；
 * 数据范围 = 各角色数据范围的并集，{@code scopeDeptIds} 已展开成具体部门 ID（DEPT_AND_CHILD 会包含整棵子树）。
 *
 * @param userId       用户 ID
 * @param tenantId     租户 ID
 * @param deptId       所属部门，可能为 null
 * @param superAdmin   平台超级管理员（租户 1 的 TENANT_ADMIN），跳过功能权限校验
 * @param roles        角色编码
 * @param permissions  权限码集合
 * @param dataScope    合并后的数据范围（ALL 或最宽的那一种，用于展示）
 * @param allData      数据范围是否为全租户
 * @param scopeDeptIds 可见部门 ID；allData 为 true 时为空
 * @param deptPathIds  部门路径 ID，根 → 本部门（含本部门）；判断"可见性为 DEPT 的知识库"用：
 *                     知识库所属部门在这个列表里，说明它是本部门或上级部门的知识库
 * @param deptChain    部门路径名称，根 → 本部门，用于展示
 * @param maxSecurityLevel 可见的最高文档密级（1 公开 / 2 内部 / 3 机密），取各角色最大值；超级管理员为 3
 * @param version      生成快照时的租户权限版本号
 */
public record AuthorizationDto(
        Long userId,
        Long tenantId,
        Long deptId,
        boolean superAdmin,
        List<String> roles,
        Set<String> permissions,
        String dataScope,
        boolean allData,
        List<Long> scopeDeptIds,
        List<Long> deptPathIds,
        List<String> deptChain,
        int maxSecurityLevel,
        long version) {

    /** 是否拥有权限码。超级管理员拥有全部权限。 */
    public boolean has(String permission) {
        return superAdmin || (permissions != null && permissions.contains(permission));
    }

    /** 能否看到某个密级的文档（不含"自己上传的始终可见"这条，由调用方判断）。 */
    public boolean canSeeLevel(Integer level) {
        return superAdmin || (level == null ? 2 : level) <= maxSecurityLevel;
    }

    /** 复制一份并打上版本号。 */
    public AuthorizationDto withVersion(long newVersion) {
        return new AuthorizationDto(userId, tenantId, deptId, superAdmin, roles, permissions, dataScope,
                allData, scopeDeptIds, deptPathIds, deptChain, maxSecurityLevel, newVersion);
    }
}
