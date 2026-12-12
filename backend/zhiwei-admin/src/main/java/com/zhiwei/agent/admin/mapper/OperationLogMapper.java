package com.zhiwei.agent.admin.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.zhiwei.agent.admin.entity.OperationLog;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** sys_operation_log 表的数据访问，条件查询在 resources/mapper/OperationLogMapper.xml。 */
@Mapper
public interface OperationLogMapper extends BaseMapper<OperationLog> {

}
