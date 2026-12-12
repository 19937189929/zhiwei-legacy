package com.zhiwei.agent.admin.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiwei.agent.admin.entity.ExportTask;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** export_task 表的数据访问，自定义 SQL 在 {@code resources/mapper/ExportTaskMapper.xml}。 */
@Mapper
public interface ExportTaskMapper extends BaseMapper<ExportTask> {

    /**
     * 领取任务：只有状态仍是 PENDING 时才改成 RUNNING。
     * 判断和修改在同一条 UPDATE 里完成，同一条消息被重复投递或被多个消费者同时拿到时，只有一个能得到 1。
     *
     * @return 1 领取成功；0 任务不存在或已被领取
     */
    int claim(@Param("id") Long id);

}
