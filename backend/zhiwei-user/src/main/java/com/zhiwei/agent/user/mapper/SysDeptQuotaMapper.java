package com.zhiwei.agent.user.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiwei.agent.user.entity.SysDeptQuota;
import org.apache.ibatis.annotations.Mapper;

/** sys_dept_quota（部门额度分配）。只有单表操作，在 Service 里用 Lambda 条件构造器。 */
@Mapper
public interface SysDeptQuotaMapper extends BaseMapper<SysDeptQuota> {
}
