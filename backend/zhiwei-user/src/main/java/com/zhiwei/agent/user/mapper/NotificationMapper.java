package com.zhiwei.agent.user.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiwei.agent.user.entity.Notification;
import org.apache.ibatis.annotations.Mapper;

/** sys_notification。全部是按用户的单表查询 / 更新，在 NotificationService 里用 Lambda 条件构造器。 */
@Mapper
public interface NotificationMapper extends BaseMapper<Notification> {
}
