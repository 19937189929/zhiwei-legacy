package com.zhiwei.agent.user.service;

import com.zhiwei.agent.common.mq.DirectoryChangedEvent;
import com.zhiwei.agent.common.mq.MqConstants;
import com.zhiwei.agent.common.outbox.OutboxPublisher;
import com.zhiwei.agent.user.entity.SysDept;
import com.zhiwei.agent.user.entity.SysUser;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 组织目录变更的发布者：用户改展示名、部门改名时通知其他服务同步冗余的名称。
 * 经事务消息表发送：在改名的事务里调用，改名回滚则事件不发；订阅方暂时不在线时由中继重试（mandatory 退回也会重试）。
 */
@Component
public class DirectoryEvents {

    private final OutboxPublisher outbox;

    public DirectoryEvents(OutboxPublisher outbox) {
        this.outbox = outbox;
    }

    public void userRenamed(SysUser user) {
        String name = StringUtils.hasText(user.getNickname()) ? user.getNickname() : user.getUsername();
        outbox.publish(MqConstants.EXCHANGE, MqConstants.RK_DIRECTORY_CHANGED,
                DirectoryChangedEvent.user(user.getTenantId(), user.getId(), name));
    }

    public void deptRenamed(SysDept dept) {
        outbox.publish(MqConstants.EXCHANGE, MqConstants.RK_DIRECTORY_CHANGED,
                DirectoryChangedEvent.dept(dept.getTenantId(), dept.getId(), dept.getName()));
    }
}
