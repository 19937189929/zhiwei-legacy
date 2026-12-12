package com.zhiwei.agent.admin.consumer;

import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.admin.service.ExportService;
import com.zhiwei.agent.common.mq.ExportTaskEvent;
import com.zhiwei.agent.common.mq.MqConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/**
 * 导出任务消费者。单条消息可能跑几十秒，prefetch 设置为 1，避免一个实例同时压多份报表。
 */
@Component
public class ExportTaskConsumer {

    private static final Logger log = LoggerFactory.getLogger(ExportTaskConsumer.class);

    private final ExportService exportService;

    public ExportTaskConsumer(ExportService exportService) {
        this.exportService = exportService;
    }

    /**
     * 消费导出事件。异常在这里吞掉，消息正常确认：失败状态已经由 ExportService 写入任务表，
     * 重新投递只会再失败一次。prefetch=1 配置在 application.yml 的 spring.rabbitmq.listener.simple。
     */
    @RabbitListener(queues = MqConstants.Q_EXPORT_TASK)
    public void onExport(ExportTaskEvent event) {
        log.info("export task received: {}", event.taskId());
        // 消费者运行在系统上下文：以发起导出的租户身份执行，报表只包含该企业的数据。
        // 任务按状态 CAS 抢占，重投不会重复生成；异常抛给容器退避重试，仍失败进入消费失败队列
        TenantContext.runAs(event.tenantId(), () -> exportService.process(Long.valueOf(event.taskId())));
    }
}
