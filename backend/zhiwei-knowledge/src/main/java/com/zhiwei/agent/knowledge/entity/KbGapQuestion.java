package com.zhiwei.agent.knowledge.entity;

import com.zhiwei.agent.knowledge.domain.GapStatus;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 知识缺口，映射 kb_gap_question：同一知识库内归一化后相同的问题聚合成一行。 */
@Data
@TableName("kb_gap_question")
public class KbGapQuestion {

    @TableId(type = IdType.ASSIGN_ID)
    private Long id;
    private Long tenantId;
    private Long kbId;
    private String fingerprint;
    private String question;
    private String reason;
    private Integer askCount;
    private GapStatus status;
    private Long taskId;
    private LocalDateTime firstAskedAt;
    private LocalDateTime lastAskedAt;
}
