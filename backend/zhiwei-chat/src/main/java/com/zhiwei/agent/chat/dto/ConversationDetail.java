package com.zhiwei.agent.chat.dto;

import java.util.List;

/**
 * 会话详情：会话信息 + 最近 100 条消息（按时间正序）。
 *
 * @param conversation 会话信息
 * @param messages     消息列表
 */
public record ConversationDetail(ConversationView conversation, List<MessageView> messages) {
}
