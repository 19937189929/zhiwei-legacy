package com.zhiwei.agent.common.outbox;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 一条待投递的消息，映射 sys_outbox_message。
 * <p>
 * 状态机：PENDING →（中继领取）SENDING →（Broker 确认）SENT；
 * 投递失败回到 PENDING 并按指数退避设置 next_retry_at，超过最大次数进入 FAILED 等待人工处理。
 * SENDING 超过 60 秒没有结果（领取它的实例崩溃了）会被重新领取。
 */
@Data
@TableName("sys_outbox_message")
public class OutboxMessage {

    public static final String PENDING = "PENDING";
    public static final String SENDING = "SENDING";
    public static final String SENT = "SENT";
    public static final String FAILED = "FAILED";

    /** 雪花 ID，同时作为 AMQP message-id，消费者可据此幂等去重。 */
    @TableId(type = IdType.INPUT)
    private Long id;
    /** 生产者服务名（spring.application.name），每个服务的中继只处理自己写入的消息。 */
    private String producer;
    /** 发起业务的租户，可为空（系统任务）；只用于排查，投递不依赖它（消息体自带租户）。 */
    private Long tenantId;
    private String exchangeName;
    private String routingKey;
    /** 消息体的完整类名，中继按它反序列化后交给 RabbitTemplate，保持 __TypeId__ 头与直接发送时一致。 */
    private String payloadType;
    /** 消息体 JSON。 */
    private String payload;
    private String status;
    private Integer attempts;
    private LocalDateTime nextRetryAt;
    private LocalDateTime claimedAt;
    private String lastError;
    private String requestId;
    private LocalDateTime createdAt;
    private LocalDateTime sentAt;
}
