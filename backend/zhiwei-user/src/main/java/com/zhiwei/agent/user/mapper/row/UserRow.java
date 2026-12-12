package com.zhiwei.agent.user.mapper.row;

import lombok.Data;

import java.time.LocalDateTime;

/** 用户管理列表的一行：账号字段 + 所属部门名称（LEFT JOIN sys_dept）。 */
@Data
public class UserRow {

    private Long id;
    private String username;
    private String nickname;
    private String email;
    private Long deptId;
    private String deptName;
    private Integer status;
    private LocalDateTime lastLoginAt;
    private LocalDateTime createdAt;
}
