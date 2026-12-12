package com.zhiwei.agent.user.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiwei.agent.user.entity.SysRole;
import com.zhiwei.agent.user.mapper.row.RoleRow;
import com.zhiwei.agent.user.mapper.row.UserRoleRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.Collection;
import java.util.List;

/**
 * sys_role（租户表）。按编码 / ID 查角色用 LambdaQueryWrapper；需要关联用户的查询写在 SysRoleMapper.xml。
 */
@Mapper
public interface SysRoleMapper extends BaseMapper<SysRole> {

    /** 用户持有的角色（含停用的，调用方自行过滤）。 */
    List<SysRole> selectRolesOfUser(@Param("userId") Long userId);

    /** 一批用户各自的角色，用户列表页一次查出，避免 N+1。 */
    List<UserRoleRow> selectRolesOfUsers(@Param("userIds") Collection<Long> userIds);

    /** 当前租户的角色列表，带成员数。 */
    List<RoleRow> selectWithUserCount();
}
