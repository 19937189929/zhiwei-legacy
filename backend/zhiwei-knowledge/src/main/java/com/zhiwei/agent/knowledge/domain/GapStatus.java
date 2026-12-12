package com.zhiwei.agent.knowledge.domain;

/**
 * 知识缺口状态。只有待处理（OPEN）的缺口能被转任务或忽略（Mapper 里按 OPEN 做 CAS）；
 * TASKED 和 IGNORED 之间不能互相改写，否则任务关联会被覆盖。
 * 例外：已忽略的问题之后又被问到，聚合写入时会重新打开（见 KbGapQuestionMapper.record）。
 */
public enum GapStatus {

    OPEN,
    /** 已转成补充资料任务。 */
    TASKED,
    /** 运营判断无需补充。 */
    IGNORED
}
