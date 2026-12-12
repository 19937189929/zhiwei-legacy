package com.zhiwei.agent.user.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiwei.agent.user.entity.ApiToken;
import org.apache.ibatis.annotations.Mapper;

/** sys_api_token（平台表）。查询、吊销、更新使用时间都是单表简单条件，在 Service 里用 Lambda 条件构造器。 */
@Mapper
public interface ApiTokenMapper extends BaseMapper<ApiToken> {
}
