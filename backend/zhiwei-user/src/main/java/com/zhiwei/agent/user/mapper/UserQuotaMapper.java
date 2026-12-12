package com.zhiwei.agent.user.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiwei.agent.user.entity.UserQuota;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * user_quota。按用户查询、修改上限等单表操作在 QuotaService 里用 Lambda 条件构造器；
 * 这里只保留依赖"单条 UPDATE 原子性"的记账语句（UserQuotaMapper.xml）。
 */
@Mapper
public interface UserQuotaMapper extends BaseMapper<UserQuota> {

    /** 跨月自动重置并累加本月用量。 */
    int deduct(@Param("userId") Long userId, @Param("period") String period, @Param("tokens") long tokens);

    /** 存储用量增减，结果不小于 0。 */
    int addStorage(@Param("userId") Long userId, @Param("delta") long delta);

    /** 预占存储空间：已用 + 本次不超过上限才累加，返回 0 表示空间不足。 */
    int reserveStorage(@Param("userId") Long userId, @Param("bytes") long bytes);
}
