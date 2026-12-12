package com.zhiwei.agent.chat.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.zhiwei.agent.common.db.entity.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 对话消息，映射表 chat_message。一轮问答产生两条：用户提问（USER）与助手回答（ASSISTANT）。
 * 主键、created_at、updated_at、deleted 继承自 BaseEntity。
 * <p>
 * citations 用 JSON 文本存储而不是单独建表：引用只随消息整体读取，
 * 建表会让"列出历史消息"多一次 join，收益不大。
 * 注意：这是有意为之的取舍，如果后续要做"按文档反查被引用次数"，应改为独立表。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("chat_message")
public class ChatMessage extends BaseEntity {

    /** 所属会话，对应 chat_message.conversation_id，逻辑外键关联 chat_conversation.id。 */
    private Long conversationId;

    /** 消息所属用户，对应 chat_message.user_id，关联 sys_user.id；冗余存储便于按用户统计与权限校验。 */
    private Long userId;

    /** 角色，对应 chat_message.role：USER 用户提问；ASSISTANT 助手回答。 */
    private String role;

    /**
     * 消息正文，对应 chat_message.content（LONGTEXT）。助手消息是 Markdown，正文中的 [1] [2] 对应 citations 的下标 +1。
     * 流式生成期间为空串，结束时一次性写入；中途断开时保存已生成的部分。
     */
    private String content;

    /**
     * 消息状态，对应 chat_message.status，取值见 MessageStatus：
     * STREAMING 生成中（助手消息刚插入时）；DONE 完成（用户消息直接为 DONE）；FAILED 生成失败或被中断。
     */
    private String status;

    /** 引用来源 JSON 数组，对应 chat_message.citations，元素结构见 {@code Citation}；没有引用时为 null。 */
    private String citations;

    /** 回答的数据来自数据类工具（额度、用量、文档状态……），对应 chat_message.tool_answered；没有引用也不算知识缺口。 */
    private Boolean toolAnswered;

    /** 本轮输入 token 数，对应 chat_message.tokens_in，由 Python 的 usage 事件给出；用户消息为 0。 */
    private Long tokensIn;

    /** 本轮输出 token 数，对应 chat_message.tokens_out。 */
    private Long tokensOut;

    /** Python 侧从收到请求到生成结束的耗时，单位毫秒，对应 chat_message.latency_ms。 */
    private Long latencyMs;

    /** 实际使用的模型名，对应 chat_message.model；离线模式为 offline-extractive。用户消息为 null。 */
    private String model;

    /** 失败原因，对应 chat_message.error_message，最多 500 字；成功时为 null。 */
    private String errorMessage;
}
