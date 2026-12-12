package com.zhiwei.agent.user.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.zhiwei.agent.common.db.entity.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 部门（组织树），对应表 sys_dept，租户级表。
 * <p>
 * ancestors 存祖先路径（如 {@code 0,2001,2003}），"本部门及以下" = {@code id = x OR FIND_IN_SET(x, ancestors)}，
 * 迁移部门时整棵子树的 ancestors 用一条 UPDATE 前缀替换，见 SysDeptMapper.xml#rewriteSubtreeAncestors。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sys_dept")
public class SysDept extends BaseEntity {

    /** 所属租户。 */
    private Long tenantId;
    /** 上级部门，0 为根。 */
    private Long parentId;
    /** 祖先路径，根部门为 "0"。 */
    private String ancestors;
    /** 部门名称。 */
    private String name;
    /** 同级排序。 */
    private Integer sort;
    /** 负责人用户 ID。 */
    private Long leaderId;
    /** 1 正常 0 停用。 */
    private Integer status;
}
