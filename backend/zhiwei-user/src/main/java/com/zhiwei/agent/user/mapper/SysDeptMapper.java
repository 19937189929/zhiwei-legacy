package com.zhiwei.agent.user.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiwei.agent.user.entity.SysDept;
import com.zhiwei.agent.user.mapper.row.DeptRow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.Collection;
import java.util.List;

/**
 * sys_dept（租户表）。按 ID / 父 ID 的简单查询、子部门计数用 LambdaQueryWrapper；
 * 子树展开、带负责人和人数的树、整棵子树迁移写在 SysDeptMapper.xml。
 */
@Mapper
public interface SysDeptMapper extends BaseMapper<SysDept> {

    /**
     * 展开子树：给定部门本身及其全部下级部门的 ID。
     * 依据 ancestors（祖先路径）用 FIND_IN_SET 判断，一条 SQL 取整棵子树，不需要递归查询。
     */
    List<Long> selectSubtreeIds(@Param("deptIds") Collection<Long> deptIds);

    /** 当前租户的全部部门，带负责人姓名与直属成员数，用于组织架构树。 */
    List<DeptRow> selectTreeRows();

    /**
     * 迁移子树：把所有祖先路径以 oldPrefix 开头的部门改成以 newPrefix 开头。
     *
     * @param oldPrefix 被移动部门原来的"祖先路径,自身 ID"，如 0,2001,2003
     * @param newPrefix 移动后的"祖先路径,自身 ID"，如 0,2001,2006,2003
     * @return 受影响的下级部门数
     */
    int moveSubtree(@Param("tenantId") Long tenantId,
                    @Param("oldPrefix") String oldPrefix,
                    @Param("newPrefix") String newPrefix);
}
