package com.zhiwei.agent.user.mapper.row;

import lombok.Data;

/** 部门树查询的一行：部门本身 + 负责人昵称 + 直属成员数。 */
@Data
public class DeptRow {

    private Long id;
    private Long parentId;
    private String ancestors;
    private String name;
    private Integer sort;
    private Long leaderId;
    /** 负责人昵称，LEFT JOIN sys_user 得到；负责人已删除时为 null。 */
    private String leaderName;
    private Integer status;
    /** 直属成员数（不含下级部门）。 */
    private long memberCount;
}
