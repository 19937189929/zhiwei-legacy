package com.zhiwei.agent.admin.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiwei.agent.admin.entity.AgentConfig;
import org.apache.ibatis.annotations.Mapper;

/** agent_config 表的数据访问。查询都是简单条件，用 Lambda 条件构造器写在 AgentConfigService 里，没有 XML。 */
@Mapper
public interface AgentConfigMapper extends BaseMapper<AgentConfig> {

}
