package com.zhiwei.agent.user.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiwei.agent.user.entity.SysUserRole;
import org.apache.ibatis.annotations.Mapper;

/** sys_user_role 用户-角色关联。只有单表等值操作，全部在 Service 里用 LambdaQueryWrapper 完成。 */
@Mapper
public interface SysUserRoleMapper extends BaseMapper<SysUserRole> {
}
