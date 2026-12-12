package com.zhiwei.agent.user.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.zhiwei.agent.common.security.DataScopeFilter;
import com.zhiwei.agent.user.entity.SysUser;
import com.zhiwei.agent.user.mapper.row.UserRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * sys_user 表的数据访问。
 * <p>
 * 分层约定：按主键 / 单字段等值的简单查询、简单计数在 Service 里用 LambdaQueryWrapper；
 * 多表 JOIN、动态多条件、数据权限过滤这类复杂 SQL 写在 resources/mapper/SysUserMapper.xml。
 * 租户条件由 MyBatis-Plus 租户拦截器自动追加（XML 里的语句同样会被改写）。
 */
@Mapper
public interface SysUserMapper extends BaseMapper<SysUser> {


    /**
     * 用户管理分页：关键字、部门（含全部下级部门）、角色、状态四个可选条件，再叠加操作人的数据范围。
     *
     * @param deptId 部门筛选，按 ancestors 展开到整棵子树
     * @param roleId 角色筛选，EXISTS 子查询，不会因为一个用户多个角色而重复出行
     * @param scope  操作人的数据范围；isAll 时不追加条件
     */
    IPage<UserRow> pageSystem(IPage<UserRow> page,
                              @Param("keyword") String keyword,
                              @Param("deptId") Long deptId,
                              @Param("roleId") Long roleId,
                              @Param("status") Integer status,
                              @Param("scope") DataScopeFilter scope);

    /**
     * 租户内除 excludeUserId 外、状态正常且持有 TENANT_ADMIN 角色的用户数。
     * "最后一个租户管理员不能被摘掉角色 / 停用"的判断依据。
     */
    /** 租户内正常状态、持有某个角色的用户 ID（企业额度提醒发给全部租户管理员）。显式带租户，系统上下文中也能用。 */
    java.util.List<Long> selectActiveUserIdsByRoleCode(@Param("tenantId") Long tenantId, @Param("code") String code);

    long countOtherActiveTenantAdmins(@Param("tenantId") Long tenantId,
                                      @Param("excludeUserId") Long excludeUserId);
}
