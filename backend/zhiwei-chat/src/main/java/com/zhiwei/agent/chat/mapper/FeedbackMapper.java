package com.zhiwei.agent.chat.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiwei.agent.chat.entity.Feedback;
import org.apache.ibatis.annotations.Mapper;

/**
 * chat_feedback 表的数据访问。按消息查评价、按处理状态分页、差评计数都是单表简单条件，
 * 在 Service 里用 Lambda 条件构造器完成，没有 XML。
 */
@Mapper
public interface FeedbackMapper extends BaseMapper<Feedback> {
}
