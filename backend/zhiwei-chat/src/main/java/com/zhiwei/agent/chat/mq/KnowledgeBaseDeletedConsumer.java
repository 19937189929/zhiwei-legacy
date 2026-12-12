package com.zhiwei.agent.chat.mq;

import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.chat.bridge.ChatEventPublisher;
import com.zhiwei.agent.chat.mapper.ConversationMapper;
import com.zhiwei.agent.common.enums.NoticeType;
import com.zhiwei.agent.common.mq.KnowledgeBaseDeletedEvent;
import com.zhiwei.agent.common.mq.MqConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 知识库删除事件消费者：归档绑定了该知识库的会话，并通知受影响的用户。
 * <p>
 * 为什么需要它：会话创建时绑定了知识库，之后知识库被删除，会话就失去了检索范围。
 * 如果不处理，用户点进历史会话继续提问会得到一条"知识库不存在"的错误，体验很差；
 * 归档后前端显示"已归档"，用户明白要新建会话。
 * <p>
 * 一致性：查受影响的用户、归档、把通知写进事务消息表放在同一个事务里。
 * 任何一步失败整体回滚、抛给容器退避重试——重试时会话仍是未归档状态，能重新算出完整的用户列表；
 * 如果分开提交，归档成功、通知发到一半失败，重试时已经查不到这些用户，剩下的人永远收不到通知。
 * <p>
 * 幂等：archiveByKb 只更新 archived = 0 的行。重复消息到达时没有可归档的会话，直接返回，不会重复通知。
 */
@Component
public class KnowledgeBaseDeletedConsumer {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeBaseDeletedConsumer.class);

    private final ConversationMapper conversationMapper;
    private final ChatEventPublisher events;
    private final TransactionTemplate transactionTemplate;

    public KnowledgeBaseDeletedConsumer(ConversationMapper conversationMapper, ChatEventPublisher events,
                                        TransactionTemplate transactionTemplate) {
        this.conversationMapper = conversationMapper;
        this.events = events;
        this.transactionTemplate = transactionTemplate;
    }

    @RabbitListener(queues = MqConstants.Q_CHAT_KB_DELETED)
    public void onKnowledgeBaseDeleted(KnowledgeBaseDeletedEvent event) {
        if (event == null || event.knowledgeBaseId() == null) {
            return;
        }
        // 消费者运行在系统上下文：以事件里的租户身份执行，归档 SQL 限定在该租户，发出的通知也带上租户。
        // 共享知识库可能被同部门 / 全公司的很多人绑定过对话，这些会话都会被归档、每个人都会收到通知
        TenantContext.runAs(event.tenantId(), () -> transactionTemplate.executeWithoutResult(status -> handle(event)));
    }

    private void handle(KnowledgeBaseDeletedEvent event) {
        Long kbId = Long.valueOf(event.knowledgeBaseId());
        // 先取受影响的用户，再归档：归档后这些会话不再满足 archived = 0，查不到用户列表
        List<Long> userIds = conversationMapper.userIdsByKb(kbId);
        int archived = conversationMapper.archiveByKb(kbId);
        log.info("knowledge base deleted kb={} archived {} conversations of {} users", kbId, archived, userIds.size());
        if (archived == 0) {
            return;
        }
        for (Long userId : userIds) {
            events.notify(userId, NoticeType.KNOWLEDGE, "知识库已删除",
                    "知识库《" + event.name() + "》已被删除，引用它的会话已归档为只读。如需继续提问，请新建会话。");
        }
    }
}
