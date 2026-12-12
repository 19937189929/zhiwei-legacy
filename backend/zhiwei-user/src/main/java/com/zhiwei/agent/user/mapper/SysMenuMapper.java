package com.zhiwei.agent.user.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiwei.agent.user.entity.SysMenu;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * sys_menu（平台级，不带 tenant_id）。
 * 全量菜单、按 ID 查询走 LambdaQueryWrapper；"用户拥有的菜单"要跨三张表求并集，写在 SysMenuMapper.xml。
 */
@Mapper
public interface SysMenuMapper extends BaseMapper<SysMenu> {

    /**
     * 用户实际拥有的菜单 = 用户所有启用角色的菜单并集，且菜单本身是启用状态；
     * 非平台租户再排除「平台管理」菜单（与 {@link com.zhiwei.agent.user.entity.SysTenant#canUse} 一致）。
     *
     * @param userId   用户 ID
     * @param platform 用户是否属于平台运营方租户
     */
    List<SysMenu> selectGrantedMenus(@Param("userId") Long userId, @Param("platform") boolean platform);
}
