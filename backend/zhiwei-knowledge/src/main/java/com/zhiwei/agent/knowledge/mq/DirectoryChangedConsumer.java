package com.zhiwei.agent.knowledge.mq;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.common.mq.DirectoryChangedEvent;
import com.zhiwei.agent.common.mq.MqConstants;
import com.zhiwei.agent.knowledge.entity.KnowledgeBase;
import com.zhiwei.agent.knowledge.mapper.KnowledgeBaseMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/**
 * 同步知识库上冗余的创建者 / 部门名称。
 * <p>
 * 按 (租户, 用户 / 部门 ID) 覆盖写新名称，重复消费结果一样，天然幂等；乱序到达的旧事件可能把名称改回旧值，
 * 但名称只用于展示，下一次改名就会纠正，这里不为它引入版本号。
 * 运行在系统上下文（没有租户），条件里显式带 tenant_id。
 */
@Component
public class DirectoryChangedConsumer {

    private static final Logger log = LoggerFactory.getLogger(DirectoryChangedConsumer.class);

    private final KnowledgeBaseMapper knowledgeBaseMapper;

    public DirectoryChangedConsumer(KnowledgeBaseMapper knowledgeBaseMapper) {
        this.knowledgeBaseMapper = knowledgeBaseMapper;
    }

    @RabbitListener(queues = MqConstants.Q_KNOWLEDGE_DIRECTORY)
    public void onChanged(DirectoryChangedEvent event) {
        if (event == null || event.id() == null || event.tenantId() == null) {
            return;
        }
        int updated = switch (event.kind()) {
            case DirectoryChangedEvent.USER -> knowledgeBaseMapper.update(null, Wrappers.<KnowledgeBase>lambdaUpdate()
                    .set(KnowledgeBase::getOwnerName, event.name())
                    .eq(KnowledgeBase::getTenantId, event.tenantId())
                    .eq(KnowledgeBase::getOwnerId, event.id()));
            case DirectoryChangedEvent.DEPT -> knowledgeBaseMapper.update(null, Wrappers.<KnowledgeBase>lambdaUpdate()
                    .set(KnowledgeBase::getDeptName, event.name())
                    .eq(KnowledgeBase::getTenantId, event.tenantId())
                    .eq(KnowledgeBase::getDeptId, event.id()));
            default -> 0;
        };
        log.info("directory changed {} {} -> '{}', {} knowledge bases updated",
                event.kind(), event.id(), event.name(), updated);
    }
}
