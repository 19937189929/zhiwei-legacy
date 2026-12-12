package com.zhiwei.agent.user.mapper.row;

import lombok.Data;

import java.time.LocalDateTime;

/** 租户列表的一行：租户字段 + 成员数。 */
@Data
public class TenantRow {

    private Long id;
    private String code;
    private String name;
    private Integer status;
    private LocalDateTime expireAt;
    private String contactName;
    private String contactPhone;
    private Integer allowRegister;
    private long userCount;
    private LocalDateTime createdAt;
}
