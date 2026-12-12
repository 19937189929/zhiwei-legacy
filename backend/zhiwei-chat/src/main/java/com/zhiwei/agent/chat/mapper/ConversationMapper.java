package com.zhiwei.agent.chat.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zhiwei.agent.chat.entity.Conversation;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDate;
import java.util.List;

/**
 * chat_conversation 表的数据访问。会话分页、最近会话等单表查询在 Service 里用 Lambda 条件构造器；
 * 原子计数、按天聚合、带状态条件的批量归档写在 {@code resources/mapper/ConversationMapper.xml}。
 */
@Mapper
public interface ConversationMapper extends BaseMapper<Conversation> {

    /**
     * 原子增加消息数并刷新最后消息时间。用 SQL 自增而不是读改写，避免同一会话并发提问时计数丢失。
     *
     * @param delta     增加的消息条数，每轮问答为 2
     * @param timestamp 毫秒时间戳
     */
    int touch(@Param("id") Long id, @Param("delta") int delta, @Param("timestamp") long timestamp);

    /** 按创建日期统计新建会话数，运营看板的每日新会话曲线；没有会话的日期不返回，由调用方补 0。 */
    List<DayCount> countByDay(@Param("from") LocalDate from);

    /**
     * 知识库被删除后，归档绑定它的全部会话（archived = 1）。
     *
     * @return 被归档的会话数
     */
    int archiveByKb(@Param("kbId") Long kbId);

    /** 绑定了该知识库的正常会话的所属用户，去重后用于发站内信。 */
    List<Long> userIdsByKb(@Param("kbId") Long kbId);

    /**
     * 单日新建会话数。
     *
     * @param date  日期
     * @param count 当天新建的会话数
     */
    record DayCount(LocalDate date, Long count) {
    }
}
