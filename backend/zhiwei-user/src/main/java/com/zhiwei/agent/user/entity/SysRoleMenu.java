package com.zhiwei.agent.user.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 角色-菜单关联，对应表 sys_role_menu。
 * 联合主键、没有 id / 逻辑删除列，所以不继承 BaseEntity，也不走 selectById / deleteById；
 * 写入是先按条件删除旧关联、再逐行插入（数量很少），删除用 LambdaQueryWrapper。平台级表，不带 tenant_id。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@TableName("sys_role_menu")
public class SysRoleMenu {

    /** 角色 ID。 */
    private Long roleId;
    /** 菜单 ID。 */
    private Long menuId;
}
