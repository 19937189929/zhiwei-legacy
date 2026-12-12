package com.zhiwei.agent.chat.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 用户对助手回答的评价，映射表 chat_feedback。
 * 一条消息可以反复修改评价，因此 message_id 建唯一索引，更新而不是新增。
 * 没有继承 BaseEntity：不需要逻辑删除，也不需要 updated_at。
 */
@Data
@TableName("chat_feedback")
public class Feedback {

    /** 主键，雪花 ID。 */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 被评价的助手消息，对应 chat_feedback.message_id，关联 chat_message.id，唯一。 */
    private Long messageId;

    /** 所属会话，对应 chat_feedback.conversation_id，关联 chat_conversation.id。 */
    private Long conversationId;

    /** 评价人，对应 chat_feedback.user_id，关联 sys_user.id。 */
    private Long userId;

    /** 反馈时的昵称快照，对应 chat_feedback.username，避免运营列表逐条回查用户服务。 */
    private String username;

    /**
     * 对应的用户提问快照，对应 chat_feedback.question，最多 500 字。
     * 存快照而不是只存 ID：即使原消息被删除，运营仍能判断反馈上下文。
     */
    private String question;

    /** 助手回答前 300 字快照，对应 chat_feedback.answer_preview。 */
    private String answerPreview;

    /** 评分，对应 chat_feedback.rating：1 有帮助，-1 没帮助。 */
    private Integer rating;

    /** 用户补充说明，对应 chat_feedback.comment，最多 500 字，可为空。 */
    private String comment;

    /** 是否已处理，对应 chat_feedback.handled：0 待处理，1 已处理。用户修改评价后重置为 0。 */
    private Integer handled;

    /** 运营处理备注，对应 chat_feedback.handle_note，只对运营可见。 */
    private String handleNote;

    /** 处理人，对应 chat_feedback.handled_by，关联 sys_user.id（管理员）。 */
    private Long handledBy;

    /** 首次提交时间，对应 chat_feedback.created_at；修改评价不会更新它。 */
    private LocalDateTime createdAt;

    /** 处理时间，对应 chat_feedback.handled_at，未处理时为 null。 */
    private LocalDateTime handledAt;
}
