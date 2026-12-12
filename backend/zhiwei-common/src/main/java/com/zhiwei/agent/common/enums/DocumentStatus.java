package com.zhiwei.agent.common.enums;

/**
 * 文档解析状态机：
 * PENDING -> PROCESSING -> READY
 * PENDING/PROCESSING -> FAILED -> PENDING（人工或自动重试）
 * READY -> SUPERSEDED（同一版本组的新版本解析完成后，旧版本退出检索，记录保留供历史引用打开）
 * <p>
 * 状态以枚举名字符串存入 kb_document.status，只由 zhiwei-knowledge 修改；ai-service 通过回调报告结果，不直接写状态。
 */
public enum DocumentStatus {
    /** 已上传、解析任务已投递或正在等待自动重试。 */
    PENDING,
    /** 解析中。此状态下拒绝用户手动重试，避免同一文档并发解析。 */
    PROCESSING,
    /** 解析成功，全文已写入 ES、片段已写入向量库，可参与检索与问答。 */
    READY,
    /** 解析失败且自动重试已用尽（或任务投递、索引写入失败），等待用户手动重试。 */
    FAILED,
    /** 已被新版本取代：不再参与检索与问答，也不计入知识库文档数，但记录与原文保留。 */
    SUPERSEDED;

    /** 是否为终态。终态下不会再有自动流转，只能由用户手动重试回到 PENDING。 */
    public boolean isTerminal() {
        return this == READY || this == FAILED || this == SUPERSEDED;
    }
}
