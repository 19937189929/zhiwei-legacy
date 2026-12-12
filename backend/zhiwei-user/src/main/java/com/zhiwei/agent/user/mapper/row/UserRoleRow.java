package com.zhiwei.agent.user.mapper.row;

import lombok.Data;

/** 用户与角色的关联行（带角色编码与名称），用户列表一次取回整页用户的角色。 */
@Data
public class UserRoleRow {

    private Long userId;
    private Long roleId;
    private String code;
    private String name;
}
