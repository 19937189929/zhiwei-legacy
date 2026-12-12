package com.zhiwei.agent.knowledge.mq;

import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.context.UserContext;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.common.mq.OperationLogEvent;
import com.zhiwei.agent.common.util.Texts;
import com.zhiwei.agent.common.outbox.OutboxPublisher;
import com.zhiwei.agent.common.enums.NoticeType;
import com.zhiwei.agent.common.mq.DocumentDeletedEvent;
import com.zhiwei.agent.common.mq.KnowledgeBaseDeletedEvent;
import com.zhiwei.agent.common.mq.IngestTaskEvent;
import com.zhiwei.agent.common.mq.MqConstants;
import com.zhiwei.agent.common.mq.NoticeEvent;
import com.zhiwei.agent.common.util.TraceIds;
import com.zhiwei.agent.knowledge.entity.KbDocument;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/**
 * 知识服务的消息出口。所有事件都经 {@link OutboxPublisher} 写进事务消息表：
 * 在业务事务里调用时与业务数据一起提交、提交后才投递；MQ 不可用时由中继按退避重试，不会丢，也不会阻断业务。
 * 消费方（Python 解析、对话服务、账号服务）都已按消息 ID / 业务状态做了幂等。
 */
@Component
public class KnowledgeEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeEventPublisher.class);

    private final OutboxPublisher outbox;

    public KnowledgeEventPublisher(OutboxPublisher outbox) {
        this.outbox = outbox;
    }

    /**
     * 投递解析任务到 agent.ingest.task，Python 立即消费。
     *
     * @param attempt 本次是第几次尝试（从 0 开始），Python 原样带回日志，便于排查
     */
    public void dispatchIngest(KbDocument document, int attempt) {
        IngestTaskEvent event = new IngestTaskEvent(
                String.valueOf(document.getId()),
                String.valueOf(document.getKbId()),
                String.valueOf(document.getOwnerId()),
                document.getFileName(),
                document.getFileType(),
                attempt,
                // 把当前请求的 requestId 带进消息，Python 处理时写入日志，链路可串联到上传请求
                MDC.get(TraceIds.REQUEST_ID),
                tenantOf(document));
        outbox.publish(MqConstants.EXCHANGE, MqConstants.RK_INGEST_TASK, event);
        log.info("dispatched ingest task doc={} attempt={}", document.getId(), attempt);
    }

    /**
     * 投递到重试延迟队列 agent.ingest.retry，30 秒后自动转回任务队列被 Python 消费。
     *
     * @param attempt 已失败次数，即下一次是第几次尝试
     */
    public void scheduleRetry(KbDocument document, int attempt) {
        IngestTaskEvent event = new IngestTaskEvent(
                String.valueOf(document.getId()),
                String.valueOf(document.getKbId()),
                String.valueOf(document.getOwnerId()),
                document.getFileName(),
                document.getFileType(),
                attempt,
                MDC.get(TraceIds.REQUEST_ID),
                tenantOf(document));
        outbox.publish(MqConstants.EXCHANGE, MqConstants.RK_INGEST_RETRY, event);
        log.info("scheduled ingest retry doc={} attempt={}", document.getId(), attempt);
    }

    /**
     * 文档所属企业。刚上传的文档由租户拦截器在 SQL 里补 tenant_id，实体字段可能还是 null，这时取当前请求的租户。
     */
    private static String tenantOf(KbDocument document) {
        Long tenantId = document.getTenantId() != null ? document.getTenantId() : TenantContext.get();
        return tenantId == null ? null : String.valueOf(tenantId);
    }

    /**
     * 通知 Python 删除该文档的向量索引。发送失败只记日志，不影响已经生效的删除。
     */
    public void documentDeleted(KbDocument document) {
        outbox.publish(MqConstants.EXCHANGE, MqConstants.RK_DOCUMENT_DELETED,
                new DocumentDeletedEvent(String.valueOf(document.getId()), String.valueOf(document.getKbId())));
    }

    /**
     * 知识库删除后广播，对话服务消费后归档绑定了它的会话。
     * <p>
     * 知识库的删除已经提交，事件发送失败不能回滚业务；发送失败只记日志，
     * 代价是相关会话不会被自动归档——下次提问时仍会走"知识库不存在"的校验并给出错误，不影响正确性。
     */
    public void knowledgeBaseDeleted(Long tenantId, String knowledgeBaseId, String ownerId, String name) {
        outbox.publish(MqConstants.EXCHANGE, MqConstants.RK_KB_DELETED,
                new KnowledgeBaseDeletedEvent(tenantId, knowledgeBaseId, ownerId, name));
        log.info("published knowledge base deleted kb={}", knowledgeBaseId);
    }

    /**
     * 发送站内信事件，由账号服务消费写入 sys_notification。
     * 通知不是关键路径，发送失败只记 warn，不抛出、不影响主流程。
     *
     * @param type 通知分类
     */
    /**
     * 机密文档的访问审计（下载、生成下载链接、调整密级），经事务消息表发给运营服务写审计日志。
     */
    public void audit(Long tenantId, String action, KbDocument document, String detail) {
        LoginUser operator = UserContext.get();
        outbox.publish(MqConstants.EXCHANGE, MqConstants.RK_OPERATION_LOG, new OperationLogEvent(
                tenantId,
                operator == null ? null : operator.id(),
                operator == null ? "system" : operator.nickname(),
                action,
                "document:" + document.getId(),
                Texts.truncate("《" + document.getTitle() + "》" + (detail == null ? "" : " " + detail), 1000),
                "",
                System.currentTimeMillis()));
    }

    public void notify(Long tenantId, Long userId, NoticeType type, String title, String content) {
        outbox.publish(MqConstants.EXCHANGE, MqConstants.RK_NOTICE,
                NoticeEvent.toUser(tenantId, String.valueOf(userId), type.name(), title, content));
    }
}
