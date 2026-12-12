package com.zhiwei.agent.common.outbox;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;

/**
 * sys_outbox_message（平台表，不在租户白名单内，中继运行在系统上下文）。
 * 候选消息查询、清理用 Lambda 条件构造器；领取与状态回写是带条件的原子更新，写在 OutboxMessageMapper.xml。
 */
@Mapper
public interface OutboxMessageMapper extends BaseMapper<OutboxMessage> {

    /**
     * 领取一条消息：只有 PENDING 且到了重试时间、或 SENDING 已超时的消息能被领取。
     * 发送线程与中继线程、多个实例之间靠这条 CAS 保证同一条消息同一时刻只有一个人在发。
     *
     * @param staleBefore SENDING 状态的领取时间早于它视为领取者已失联
     * @return 1 领取成功；0 已被别人领取或已发送
     */
    int claim(@Param("id") Long id, @Param("now") LocalDateTime now, @Param("staleBefore") LocalDateTime staleBefore);

    /** 确认送达：只有仍处于 SENDING 的消息才改成 SENT。 */
    int markSent(@Param("id") Long id, @Param("now") LocalDateTime now);

    /**
     * 投递失败：次数 +1，未超上限回到 PENDING 并设置下次重试时间，超过上限进入 FAILED。
     */
    int markFailed(@Param("id") Long id,
                   @Param("nextRetryAt") LocalDateTime nextRetryAt,
                   @Param("maxAttempts") int maxAttempts,
                   @Param("error") String error);
}
