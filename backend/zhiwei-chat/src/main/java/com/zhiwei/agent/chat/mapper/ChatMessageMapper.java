package com.zhiwei.agent.chat.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiwei.agent.chat.entity.ChatMessage;
import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;

import java.util.List;

/**
 * chat_message 表的数据访问。按会话取最近消息、取上一条提问等单表查询在 Service 里用 Lambda 条件构造器；
 * 聚合统计写在 {@code resources/mapper/ChatMessageMapper.xml}。
 */
@Mapper
public interface ChatMessageMapper extends BaseMapper<ChatMessage> {

    /**
     * 全部已完成助手消息的平均生成耗时（毫秒），运营看板"平均响应"指标。
     * 只统计 DONE，失败与中断的消息耗时没有意义。
     */
    long averageLatency();

    /** 锁住消息行（必须在事务里调用），返回 null 表示消息不存在。 */
    Long lockForUpdate(@Param("id") Long id);

    /**
     * 回写一轮回答的最终结果（内容、状态、用量、引用），只在消息仍是 STREAMING 时生效。
     * 返回 0：消息已被删除，或已被兜底任务判定为中断——两种情况都不能覆盖、不能记账。
     */
    int completeStreaming(@Param("m") ChatMessage message);

    /** 把创建早于 before 仍在 STREAMING 的消息改成失败（全部租户，定时兜底任务调用）。 */
    @InterceptorIgnore(tenantLine = "true")
    int failStaleStreaming(@Param("before") LocalDateTime before, @Param("reason") String reason);
}
