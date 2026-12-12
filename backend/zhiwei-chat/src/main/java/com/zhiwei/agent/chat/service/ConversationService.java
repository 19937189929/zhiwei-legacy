package com.zhiwei.agent.chat.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import com.zhiwei.agent.api.dto.KnowledgeBaseSummaryDto;
import com.zhiwei.agent.api.feign.KnowledgeInternalClient;
import com.zhiwei.agent.api.support.Results;
import com.zhiwei.agent.chat.dto.AgentStreamRequest;
import com.zhiwei.agent.chat.dto.Citation;
import com.zhiwei.agent.chat.dto.ConversationDetail;
import com.zhiwei.agent.chat.dto.ConversationView;
import com.zhiwei.agent.chat.dto.CreateConversationRequest;
import com.zhiwei.agent.chat.dto.MessageView;
import com.zhiwei.agent.chat.entity.ChatMessage;
import com.zhiwei.agent.chat.entity.Conversation;
import com.zhiwei.agent.chat.entity.Feedback;
import com.zhiwei.agent.chat.mapper.ChatMessageMapper;
import com.zhiwei.agent.chat.mapper.ConversationMapper;
import com.zhiwei.agent.chat.mapper.FeedbackMapper;
import com.zhiwei.agent.common.api.PageResult;
import com.zhiwei.agent.common.enums.AgentMode;
import com.zhiwei.agent.common.enums.MessageRole;
import com.zhiwei.agent.common.enums.MessageStatus;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.util.Ids;
import com.zhiwei.agent.common.util.Texts;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 会话与消息读取。
 * 写消息由 ChatService 完成，这里负责查询、归属校验与视图转换。
 */
@Service
public class ConversationService {

    private final ConversationMapper conversationMapper;
    private final ChatMessageMapper messageMapper;
    private final FeedbackMapper feedbackMapper;
    /** 知识库服务的内部 Feign 客户端，用于校验会话绑定的知识库是否属于当前用户。 */
    private final KnowledgeInternalClient knowledgeClient;
    /** 解析 chat_message.citations 中存的 JSON 数组。 */
    private final ObjectMapper objectMapper;

    public ConversationService(ConversationMapper conversationMapper,
                               ChatMessageMapper messageMapper,
                               FeedbackMapper feedbackMapper,
                               KnowledgeInternalClient knowledgeClient,
                               ObjectMapper objectMapper) {
        this.conversationMapper = conversationMapper;
        this.messageMapper = messageMapper;
        this.feedbackMapper = feedbackMapper;
        this.knowledgeClient = knowledgeClient;
        this.objectMapper = objectMapper;
    }

    /**
     * 显式创建空会话（用户点"新建对话"）。
     * <p>
     * last_message_at 初始化为创建时间，否则新会话在按活跃时间排序的列表里会排到最后。
     *
     * @param userId  会话所有者
     * @param request 标题（可空，默认"新的对话"）、知识库 ID（可空）、模式（无法识别时回落到默认模式）
     */
    public Conversation create(Long userId, CreateConversationRequest request) {
        Long kbId = Ids.parseQuietly(request.kbId());
        if (kbId != null) {
            requireOwnedKb(userId, kbId);
        }
        Conversation conversation = new Conversation();
        conversation.setUserId(userId);
        conversation.setKbId(kbId);
        conversation.setTitle(Texts.truncate(
                StringUtils.hasText(request.title()) ? request.title() : "新的对话", 80));
        conversation.setMode(AgentMode.of(request.mode()).name());
        conversation.setMessageCount(0);
        conversation.setLastMessageAt(System.currentTimeMillis());
        conversation.setArchived(0);
        conversationMapper.insert(conversation);
        return conversation;
    }

    /**
     * 首次提问时隐式创建会话，标题取问题前 30 个字，用户之后可以重命名。
     * message_count 从 0 开始，由 ChatService 写入消息后统一 +2。
     */
    public Conversation createForQuestion(Long userId, Long kbId, String question, AgentMode mode) {
        if (kbId != null) {
            requireOwnedKb(userId, kbId);
        }
        Conversation conversation = new Conversation();
        conversation.setUserId(userId);
        conversation.setKbId(kbId);
        conversation.setTitle(Texts.truncate(question, 30));
        conversation.setMode(mode.name());
        conversation.setMessageCount(0);
        conversation.setLastMessageAt(System.currentTimeMillis());
        conversation.setArchived(0);
        conversationMapper.insert(conversation);
        return conversation;
    }

    /** 当前用户的会话分页；逻辑删除的会话由 MyBatis-Plus 的 @TableLogic 自动过滤。 */
    public PageResult<ConversationView> page(Long userId, long page, long size, String keyword) {
        var result = conversationMapper.selectPage(new Page<>(page, size), Wrappers.<Conversation>lambdaQuery()
                .eq(Conversation::getUserId, userId)
                .like(StringUtils.hasText(keyword), Conversation::getTitle, keyword == null ? null : keyword.strip())
                .orderByDesc(Conversation::getLastMessageAt));
        return PageResult.of(result.getRecords().stream().map(this::toView).toList(),
                result.getTotal(), page, size);
    }

    public ConversationDetail detail(Long userId, Long conversationId) {
        Conversation conversation = requireOwned(userId, conversationId);
        // 历史对话只回最近 100 条：更早的消息对用户价值低，全部返回会拖慢首屏
        List<ChatMessage> messages = new ArrayList<>(messageMapper.selectPage(new Page<>(1, 100, false),
                Wrappers.<ChatMessage>lambdaQuery()
                        .eq(ChatMessage::getConversationId, conversationId)
                        .orderByDesc(ChatMessage::getCreatedAt)
                        .orderByDesc(ChatMessage::getId)).getRecords());
        // 倒序取最近 100 条后再翻转回正序，前端按时间从上到下渲染
        Collections.reverse(messages);
        List<MessageView> views = toMessageViews(messages);
        return new ConversationDetail(toView(conversation), views);
    }

    public void rename(Long userId, Long conversationId, String title) {
        Conversation conversation = requireOwned(userId, conversationId);
        if (!StringUtils.hasText(title)) {
            throw BizException.badRequest("标题不能为空");
        }
        // 只更新标题：updateById 会把读到的消息数、最后活跃时间写回，覆盖同时进行的对话对计数的累加
        conversationMapper.update(null, Wrappers.<Conversation>lambdaUpdate()
                .set(Conversation::getTitle, Texts.truncate(title, 80))
                .eq(Conversation::getId, conversationId));
    }

    /** 删除会话只做逻辑删除，消息保留用于审计和反馈追踪。 */
    public void delete(Long userId, Long conversationId) {
        Conversation conversation = requireOwned(userId, conversationId);
        conversationMapper.deleteById(conversation.getId());
    }

    /**
     * 查询会话并校验归属。不存在返回 404，存在但属于别人返回 403。
     * 这里区分两种错误是为了方便排查；如果对外不希望暴露"该 ID 存在"，可以统一改成 404。
     */
    public Conversation requireOwned(Long userId, Long conversationId) {
        Conversation conversation = conversationMapper.selectById(conversationId);
        if (conversation == null) {
            throw BizException.notFound("会话不存在");
        }
        if (!conversation.getUserId().equals(userId)) {
            throw BizException.forbidden("无权访问该会话");
        }
        return conversation;
    }

    /**
     * 读取会话并要求可继续对话。
     * <p>
     * 归档的会话（绑定的知识库已被删除）只能查看历史，不能继续提问：
     * 继续追问会进入"会话绑定了知识库、但知识库已不存在"的矛盾状态，
     * 检索范围、引用来源都失去意义，所以直接引导用户新建会话。
     *
     * @throws BizException 409 会话已归档
     */
    public Conversation requireActive(Long userId, Long conversationId) {
        Conversation conversation = requireOwned(userId, conversationId);
        if (conversation.getArchived() != null && conversation.getArchived() == 1) {
            throw new BizException(com.zhiwei.agent.common.exception.ErrorCode.CONFLICT,
                    "该会话绑定的知识库已被删除，会话已归档。请新建会话继续提问。");
        }
        return conversation;
    }

    /**
     * 取最近若干条消息作为传给模型的上下文。
     * <p>
     * 过滤规则：
     * - 失败的回答不进入上下文，否则模型会参考一段残缺内容；
     * - 内容为空的消息（如仍在 STREAMING 的占位消息）跳过；
     * - limit 被限制在 1~30，防止上下文过长撑爆模型窗口。
     * role 转小写，与 OpenAI 风格的 user/assistant 保持一致。
     *
     * @param limit 期望的条数，一问一答算两条
     */
    public List<AgentStreamRequest.HistoryMessage> recentHistory(Long conversationId, int limit) {
        List<ChatMessage> messages = new ArrayList<>(messageMapper.selectPage(new Page<>(1, Math.clamp(limit, 1, 30), false),
                Wrappers.<ChatMessage>lambdaQuery()
                        .eq(ChatMessage::getConversationId, conversationId)
                        .in(ChatMessage::getRole, MessageRole.USER.name(), MessageRole.ASSISTANT.name())
                        .ne(ChatMessage::getStatus, "FAILED")
                        .orderByDesc(ChatMessage::getCreatedAt)
                        .orderByDesc(ChatMessage::getId)).getRecords());
        Collections.reverse(messages);
        List<AgentStreamRequest.HistoryMessage> history = new ArrayList<>(messages.size());
        for (ChatMessage message : messages) {
            if (StringUtils.hasText(message.getContent())) {
                history.add(new AgentStreamRequest.HistoryMessage(MessageRole.toApiValue(message.getRole()), message.getContent()));
            }
        }
        return history;
    }

    /**
     * 最近的会话，Agent 的 recent_conversations 工具调用，让用户可以问"我最近问过什么"。
     *
     * @param limit 1~20
     */
    public List<ConversationView> recentOf(Long userId, int limit) {
        return conversationMapper.selectPage(new Page<>(1, Math.clamp(limit, 1, 20), false),
                        Wrappers.<Conversation>lambdaQuery()
                                .eq(Conversation::getUserId, userId)
                                .orderByDesc(Conversation::getLastMessageAt)).getRecords().stream()
                .map(this::toView).toList();
    }

    /**
     * 实体转视图。ID 一律转字符串，避免前端 JS 精度丢失；
     * last_message_at 在库里是毫秒时间戳，这里按服务器时区转成 LocalDateTime 输出。
     */
    public ConversationView toView(Conversation conversation) {
        return new ConversationView(
                String.valueOf(conversation.getId()),
                conversation.getKbId() == null ? null : String.valueOf(conversation.getKbId()),
                conversation.getTitle(),
                conversation.getMode(),
                conversation.getMessageCount() == null ? 0 : conversation.getMessageCount(),
                conversation.getLastMessageAt() == null ? null
                        : LocalDateTime.ofInstant(Instant.ofEpochMilli(conversation.getLastMessageAt()),
                        ZoneId.systemDefault()),
                conversation.getCreatedAt(),
                conversation.getArchived() != null && conversation.getArchived() == 1);
    }

    /**
     * 消息转视图，并附带每条消息的评价（1 赞 / -1 踩 / 0 未评价）。
     * <p>
     * 评价用一条 IN 查询批量取回，避免逐条查询的 N+1 问题；
     * 会话只属于一个用户，所以按 message_id 取到的评价就是当前用户的。
     * toMap 的合并函数用于兜底：feedback.message_id 有唯一索引，同一消息不会有两条评价。
     */
    public List<MessageView> toMessageViews(List<ChatMessage> messages) {
        if (messages.isEmpty()) {
            return List.of();
        }
        Set<Long> ids = messages.stream().map(ChatMessage::getId).collect(Collectors.toSet());
        Map<Long, Feedback> feedback = feedbackMapper.selectList(Wrappers.<Feedback>lambdaQuery().in(Feedback::getMessageId, ids))
                .stream().collect(Collectors.toMap(Feedback::getMessageId, Function.identity(), (a, b) -> a));
        return messages.stream().map(message -> {
            Feedback fb = feedback.get(message.getId());
            return new MessageView(
                    String.valueOf(message.getId()),
                    MessageRole.toApiValue(message.getRole()),
                    message.getContent(),
                    message.getStatus(),
                    parseCitations(message.getCitations()),
                    message.getTokensIn() == null ? 0 : message.getTokensIn(),
                    message.getTokensOut() == null ? 0 : message.getTokensOut(),
                    message.getLatencyMs() == null ? 0 : message.getLatencyMs(),
                    message.getModel(),
                    message.getErrorMessage(),
                    fb == null ? 0 : fb.getRating(),
                    message.getCreatedAt());
        }).toList();
    }

    /**
     * 通过 Feign 调用知识服务校验该用户能否读取知识库：自己的、按部门 / 全公司共享给他的都可以绑定对话。
     * 访问规则只在知识服务里实现一份，这里不再自己比对 ownerId；无权时知识服务返回 403，Results.call 原样抛出。
     */
    private void requireOwnedKb(Long userId, Long kbId) {
        Results.call(() -> knowledgeClient.getBase(kbId, userId));
    }

    /** 解析引用 JSON；历史数据格式不对时返回空列表，不让一条坏数据导致整个会话打不开。 */
    private List<Citation> parseCitations(String json) {
        if (!StringUtils.hasText(json)) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<Citation>>() {
            });
        } catch (Exception e) {
            return List.of();
        }
    }
}
