package com.zhiwei.agent.common.mq;

/**
 * 消息拓扑常量。
 * <p>
 * 所有服务共用同一个 direct exchange，靠 routing key 分流：
 * <pre>
 * agent.direct
 *   ├─ ingest.task      -> agent.ingest.task      （Python 消费）
 *   ├─ ingest.retry     -> agent.ingest.retry     （TTL 延迟队列，死信回 ingest.task）
 *   ├─ document.deleted -> agent.document.deleted （Python 消费，清理向量）
 *   │                   -> agent.knowledge.index-cleanup（知识服务消费，删除 ES 全文索引）
 *   ├─ index.cleanup.retry -> agent.knowledge.index-cleanup.retry（TTL 30s 延迟队列，死信经 index.cleanup 回到清理队列）
 *   ├─ notice           -> agent.notice           （用户服务消费，写站内信）
 *   ├─ export.task      -> agent.export.task      （运营后台消费，生成 CSV 并上传 MinIO）
 *   ├─ knowledge.citation      -> agent.knowledge.citation （知识服务消费，统计文档被引用 / 被差评次数）
 *   ├─ knowledge.base.deleted  -> agent.chat.kb-deleted    （对话服务消费，归档绑定该知识库的会话）
 *   ├─ directory.changed       -> agent.knowledge.directory（知识服务消费，同步冗余的创建者 / 部门名称）
 *   ├─ operation.log           -> agent.admin.operation-log（运营服务消费，写操作审计日志）
 *   └─ knowledge.gap           -> agent.knowledge.gap      （知识服务消费，聚合知识库答不上来的问题）
 * agent.dlx（死信交换机）
 *   └─ ingest.dead      -> agent.ingest.dead      （知识服务消费，落失败状态）
 * </pre>
 * 队列由"消费者"声明，保证同一个队列的参数只有一处定义。
 */
public final class MqConstants {

    /** 业务交换机（direct 类型），所有业务消息都发到这里。 */
    public static final String EXCHANGE = "agent.direct";
    /** 死信交换机：重试耗尽的解析任务最终被路由到这里。 */
    public static final String DLX = "agent.dlx";
    /**
     * 消费失败交换机（topic）：任何监听方法在本地重试耗尽后，消息连同异常信息被转发到这里，
     * 路由键为 {@code error.<原路由键>}，进入 {@link #Q_CONSUMER_FAILED} 留存，等待排查后重放，不会静默丢弃。
     */
    public static final String FAILED_EXCHANGE = "agent.failed";
    /** 消费失败留存队列。 */
    public static final String Q_CONSUMER_FAILED = "agent.consumer.failed";

    // ---------- 路由键（routing key）：生产者发送时指定，交换机按它投递到绑定的队列 ----------

    /** 文档解析任务。 */
    public static final String RK_INGEST_TASK = "ingest.task";
    /** 解析重试：消息进入带 TTL 的延迟队列，过期后经死信路由回 ingest.task，实现延迟重试。 */
    public static final String RK_INGEST_RETRY = "ingest.retry";
    /** 文档删除，通知 Python 清理索引。 */
    public static final String RK_DOCUMENT_DELETED = "document.deleted";
    /** 全文索引清理失败后的延迟重试：进入带 TTL 的延迟队列，过期后经死信以 {@link #RK_INDEX_CLEANUP} 回到清理队列。 */
    public static final String RK_INDEX_CLEANUP_RETRY = "index.cleanup.retry";
    /** 延迟重试到期后回到清理队列用的路由键；只绑定清理队列，不会再投给 Python 的删除队列。 */
    public static final String RK_INDEX_CLEANUP = "index.cleanup";
    /** 站内通知。 */
    public static final String RK_NOTICE = "notice";
    /** 导出任务。 */
    public static final String RK_EXPORT_TASK = "export.task";
    /** 解析彻底失败，发往死信交换机。 */
    public static final String RK_INGEST_DEAD = "ingest.dead";
    /** 回答引用 / 差评事件，对话服务发出，知识服务累计文档质量指标。 */
    public static final String RK_CITATION = "knowledge.citation";
    /** 知识库被删除，知识服务发出，对话服务把绑定它的会话归档。 */
    public static final String RK_KB_DELETED = "knowledge.base.deleted";
    /** 用户改名 / 部门改名，账号服务发出，订阅方同步冗余的名称字段。 */
    public static final String RK_DIRECTORY_CHANGED = "directory.changed";
    /** 其他服务的敏感操作，运营服务消费并写审计日志。 */
    public static final String RK_OPERATION_LOG = "operation.log";
    /** 知识库答不上来的问题，对话服务发出，知识服务聚合成知识缺口。 */
    public static final String RK_KNOWLEDGE_GAP = "knowledge.gap";
    /** 对话结束后的额度结算（对话服务 -> 账号服务），与保存回答在同一个事务里写入事务消息表。 */
    public static final String RK_QUOTA_SETTLE = "quota.settle";

    // ---------- 队列名 ----------

    /** 解析任务队列，Python 消费。 */
    public static final String Q_INGEST_TASK = "agent.ingest.task";
    /** 重试延迟队列，没有消费者，只靠消息 TTL 过期后转为死信回到解析队列。 */
    public static final String Q_INGEST_RETRY = "agent.ingest.retry";
    /** 死信队列，知识服务消费，把文档标记为 FAILED 并通知用户。 */
    public static final String Q_INGEST_DEAD = "agent.ingest.dead";
    /** 文档删除队列，Python 消费。 */
    public static final String Q_DOCUMENT_DELETED = "agent.document.deleted";
    /** 全文索引清理队列，知识服务消费：与 Python 的删除队列绑定同一个路由键，各收一份删除事件。 */
    public static final String Q_KNOWLEDGE_INDEX_CLEANUP = "agent.knowledge.index-cleanup";
    /** 全文索引清理的延迟重试队列，没有消费者，消息 30 秒后过期回到清理队列。 */
    public static final String Q_KNOWLEDGE_INDEX_CLEANUP_RETRY = "agent.knowledge.index-cleanup.retry";
    /** 通知队列，用户服务消费。 */
    public static final String Q_NOTICE = "agent.notice";
    /** 导出队列，运营后台消费。 */
    public static final String Q_EXPORT_TASK = "agent.export.task";
    /** 引用统计队列，知识服务消费。 */
    public static final String Q_KNOWLEDGE_CITATION = "agent.knowledge.citation";
    /** 知识库删除队列，对话服务消费。 */
    public static final String Q_CHAT_KB_DELETED = "agent.chat.kb-deleted";
    /** 组织目录变更队列，知识服务消费。 */
    public static final String Q_KNOWLEDGE_DIRECTORY = "agent.knowledge.directory";
    /** 操作审计队列，运营服务消费。 */
    public static final String Q_ADMIN_OPERATION_LOG = "agent.admin.operation-log";
    /** 知识缺口队列，知识服务消费。 */
    public static final String Q_KNOWLEDGE_GAP = "agent.knowledge.gap";
    /** 额度结算队列，账号服务消费。 */
    public static final String Q_QUOTA_SETTLE = "agent.user.quota-settle";

    /**
     * 单条文档最多解析次数（含首次）：失败计数达到这个值就标记 FAILED，即首次失败后最多再自动重试 2 次。
     */
    public static final int MAX_INGEST_ATTEMPTS = 3;

    private MqConstants() {
    }
}
