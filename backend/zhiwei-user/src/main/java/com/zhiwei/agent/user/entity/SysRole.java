package com.zhiwei.agent.user.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.zhiwei.agent.common.db.entity.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 角色，对应表 sys_role，租户级表。绑定菜单 / 按钮（sys_role_menu）与数据范围（data_scope + sys_role_dept）。
 * 内置角色（built_in = 1）不可删除、编码不可修改。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sys_role")
public class SysRole extends BaseEntity {

    /** 租户管理员：本企业可用的全部菜单、全租户数据；租户 1 的租户管理员即平台超级管理员。 */
    public static final String TENANT_ADMIN = "TENANT_ADMIN";
    public static final String DEPT_MANAGER = "DEPT_MANAGER";
    public static final String KNOWLEDGE_ADMIN = "KNOWLEDGE_ADMIN";
    /** 普通成员：自助注册的新用户默认角色。 */
    public static final String MEMBER = "MEMBER";

    /** 所属租户。 */
    private Long tenantId;
    /** 角色编码，租户内唯一。 */
    private String code;
    /** 角色名称。 */
    private String name;
    /** ALL / DEPT_AND_CHILD / DEPT / CUSTOM / SELF。 */
    private String dataScope;
    /** 可见的最高文档密级：1 公开 / 2 内部 / 3 机密。 */
    private Integer maxSecurityLevel;
    /** 1 内置角色。 */
    private Integer builtIn;
    /** 1 启用 0 停用；停用的角色不再贡献任何权限。 */
    private Integer status;
    /** 排序。 */
    private Integer sort;
    /** 备注。 */
    private String remark;

    public boolean isBuiltInRole() {
        return builtIn != null && builtIn == 1;
    }

    public boolean isEnabled() {
        return status != null && status == 1;
    }
}
