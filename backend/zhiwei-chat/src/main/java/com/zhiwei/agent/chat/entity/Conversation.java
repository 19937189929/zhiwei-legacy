package com.zhiwei.agent.chat.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.zhiwei.agent.common.db.entity.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 会话，映射表 chat_conversation。kbId 为空表示没有绑定知识库：检索用户可读的全部知识库。
 * 主键、created_at、updated_at、deleted 继承自 BaseEntity；删除会话是逻辑删除，消息保留。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("chat_conversation")
public class Conversation extends BaseEntity {

    /** 会话所有者，对应 chat_conversation.user_id，关联 sys_user.id。 */
    private Long userId;

    /**
     * 绑定的知识库，对应 chat_conversation.kb_id，关联 knowledge_base.id。
     * 创建时确定，之后不能修改；为 null 表示通用对话。
     */
    private Long kbId;

    /** 会话标题，对应 chat_conversation.title。首条提问自动截取前 30 字，用户可重命名，最长 80 字。 */
    private String title;

    /** 回答模式，对应 chat_conversation.mode：QA 问答 / ANALYZE 分析 / REPORT 报告，决定 Python 侧的提示词。 */
    private String mode;

    /** 消息条数（用户消息 + 助手消息），对应 chat_conversation.message_count，每轮问答原子 +2。 */
    private Integer messageCount;

    /**
     * 最后一条消息的时间，毫秒时间戳，对应 chat_conversation.last_message_at。
     * 用 BIGINT 而不是 DATETIME，是为了会话列表按它倒序时有毫秒精度，同一秒内的多次提问也能排出先后。
     */
    private Long lastMessageAt;

    /**
     * 归档标记，对应 chat_conversation.archived：1 表示绑定的知识库已被删除，会话只读。
     * 知识库删除事件由知识服务通过 MQ 发出，对话服务消费后批量置 1 并给用户发站内信。
     * 归档而不是删除：历史回答与引用仍然有参考价值，用户还能回看。
     */
    private Integer archived;
}
