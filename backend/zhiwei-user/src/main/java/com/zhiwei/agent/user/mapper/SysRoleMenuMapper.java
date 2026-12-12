package com.zhiwei.agent.user.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiwei.agent.user.entity.SysRoleMenu;
import org.apache.ibatis.annotations.Mapper;

/**
 * sys_role_menu（平台表）。只有单个角色的增删查，全部用 LambdaQueryWrapper。
 */
@Mapper
public interface SysRoleMenuMapper extends BaseMapper<SysRoleMenu> {
}
