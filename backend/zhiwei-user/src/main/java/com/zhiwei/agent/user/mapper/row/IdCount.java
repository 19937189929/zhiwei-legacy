package com.zhiwei.agent.user.mapper.row;

import lombok.Data;

/**
 * 聚合查询的通用结果：某个 ID 下的计数（部门成员数、角色成员数、部门用量）。
 * 一次 GROUP BY 取回整页的计数，避免逐行 COUNT 造成 N+1。
 */
@Data
public class IdCount {

    /** 分组键。 */
    private Long id;
    /** 计数。 */
    private long cnt;
}
