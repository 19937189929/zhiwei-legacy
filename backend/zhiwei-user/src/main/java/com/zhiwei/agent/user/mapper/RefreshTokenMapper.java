package com.zhiwei.agent.user.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiwei.agent.user.entity.RefreshToken;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** sys_refresh_token（平台表）。只有 CAS 吊销写在 XML，其余单表操作在 Service 里用 Lambda 条件构造器。 */
@Mapper
public interface RefreshTokenMapper extends BaseMapper<RefreshToken> {

    /** 吊销一枚仍有效的令牌；返回 0 表示已被其他请求抢先吊销（或本就无效）。 */
    int revokeByHash(@Param("hash") String hash);
}
