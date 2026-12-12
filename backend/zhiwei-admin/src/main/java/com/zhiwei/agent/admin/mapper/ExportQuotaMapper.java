package com.zhiwei.agent.admin.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiwei.agent.admin.entity.ExportQuota;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDate;

/** sys_export_quota 表的数据访问，自定义 SQL 在 {@code resources/mapper/ExportQuotaMapper.xml}。 */
@Mapper
public interface ExportQuotaMapper extends BaseMapper<ExportQuota> {

    /**
     * 当天导出次数 +1。依赖唯一键 (user_id, stat_date)：当天首次插入 1，之后冲突时累加。
     * 一条 SQL 完成"查 + 插入或更新"，并发创建导出任务也不会丢计数。
     */
    int increment(@Param("id") long id, @Param("userId") Long userId, @Param("date") LocalDate date);

}
