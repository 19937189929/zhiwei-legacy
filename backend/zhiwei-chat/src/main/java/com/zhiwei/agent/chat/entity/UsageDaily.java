package com.zhiwei.agent.chat.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDate;

/**
 * 按天聚合的用量表。看板不直接扫描消息表，避免数据量上来后统计接口拖垮主库。
 * 每次对话结束 upsert 一次，冲突时累加。
 */
@Data
@TableName("chat_usage_daily")
public class UsageDaily {

    /** 主键，雪花 ID。只在首次插入当天记录时使用，之后的累加走 ON DUPLICATE KEY。 */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 统计日期（服务器本地时区），对应 chat_usage_daily.stat_date，与 user_id 组成唯一键。 */
    private LocalDate statDate;

    /** 用户，对应 chat_usage_daily.user_id，关联 sys_user.id。 */
    private Long userId;

    /** 当天成功完成的回答数，对应 chat_usage_daily.messages；失败或中断的回答不计入。 */
    private Long messages;

    /** 当天输入 token 合计，对应 chat_usage_daily.tokens_in。 */
    private Long tokensIn;

    /** 当天输出 token 合计，对应 chat_usage_daily.tokens_out。 */
    private Long tokensOut;
}
