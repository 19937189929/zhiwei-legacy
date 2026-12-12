package com.zhiwei.agent.user.mapper.row;

import lombok.Data;

/** 角色列表的一行：角色本身 + 成员数（只统计未删除的账号）。 */
@Data
public class RoleRow {

    private Long id;
    private String code;
    private String name;
    private String dataScope;
    private Integer maxSecurityLevel;
    private Integer builtIn;
    private Integer status;
    private Integer sort;
    private String remark;
    private long userCount;
}
