package com.zhiwei.agent.user.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiwei.agent.user.entity.SysRoleDept;
import org.apache.ibatis.annotations.Mapper;

/** sys_role_dept 角色自定义数据范围。只有单表等值操作，全部在 Service 里用 LambdaQueryWrapper 完成。 */
@Mapper
public interface SysRoleDeptMapper extends BaseMapper<SysRoleDept> {
}
