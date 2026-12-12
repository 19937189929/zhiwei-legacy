package com.zhiwei.agent.chat.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDate;
import java.util.List;

/**
 * chat_usage_daily 表的数据访问。不继承 BaseMapper：这张表只有 upsert 与聚合查询，不需要通用 CRUD。
 * 自定义 SQL 在 {@code resources/mapper/UsageDailyMapper.xml}。
 */
@Mapper
public interface UsageDailyMapper {

    /**
     * 记一次完成的回答。依赖 (stat_date, user_id) 唯一索引：当天首条插入新行，之后冲突时累加。
     * 一条 SQL 完成"查有没有 + 插入或更新"，并发写同一天同一用户也不会出现两行或丢计数。
     *
     * @param id 新行的雪花 ID，冲突更新时不会使用
     */
    int upsert(@Param("id") long id,
               @Param("date") LocalDate date,
               @Param("userId") Long userId,
               @Param("tokensIn") long tokensIn,
               @Param("tokensOut") long tokensOut);

    /** 全平台按天汇总（运营看板），日期倒序；没有数据的日期不返回。 */
    List<DailyRow> sumByDate(@Param("from") LocalDate from);

    /** 单个用户从 from 起按天汇总，用户用量页与 Python 用量工具使用。 */
    List<UsageRow> sumByUserAndDate(@Param("userId") Long userId, @Param("from") LocalDate from);

    /** 起止日期（含两端）内按天、按用户的明细，运营导出 CSV 使用。 */
    List<UsageRow> rowsBetween(@Param("start") LocalDate start, @Param("end") LocalDate end);

    /** 从 from 起全平台回答总数。 */
    long totalMessagesSince(@Param("from") LocalDate from);

    /**
     * 全平台单日汇总。
     *
     * @param date      日期
     * @param messages  回答数
     * @param tokensIn  输入 token
     * @param tokensOut 输出 token
     */
    record DailyRow(LocalDate date, Long messages, Long tokensIn, Long tokensOut) {
    }

    /**
     * 单用户单日用量。
     *
     * @param date      日期
     * @param userId    用户 ID
     * @param messages  回答数
     * @param tokensIn  输入 token
     * @param tokensOut 输出 token
     */
    record UsageRow(LocalDate date, Long userId, Long messages, Long tokensIn, Long tokensOut) {
    }
}
