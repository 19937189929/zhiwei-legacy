package com.zhiwei.agent.admin.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDate;

/**
 * 每日导出次数，对应表 sys_export_quota。
 * <p>
 * 为什么要落库而不是只放 Redis：导出会生成并保存文件，属于消耗资源的操作。
 * Redis 计数负责接口层的快速拒绝（INCR + 过期时间），这张表负责对账与审计——
 * Redis 重启丢计数时，运营仍能查到"某天某人导出了几次"。
 * 两者在每次创建任务时同步累加，Redis 计数与表中计数不一致时以表为准。
 */
@Data
@TableName("sys_export_quota")
public class ExportQuota {

    /** 主键，雪花 ID。 */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 管理员 ID。 */
    private Long userId;

    /** 统计日期。 */
    private LocalDate statDate;

    /** 当天已发起的导出次数。 */
    private Integer usedCount;
}
