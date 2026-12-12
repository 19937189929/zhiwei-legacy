package com.zhiwei.agent.chat.service;

import com.zhiwei.agent.common.mq.KnowledgeGapEvent;
import com.zhiwei.agent.chat.mapper.ConversationMapper;
import com.zhiwei.agent.chat.entity.Conversation;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import com.zhiwei.agent.api.dto.FeedbackDto;
import com.zhiwei.agent.chat.bridge.ChatEventPublisher;
import com.zhiwei.agent.chat.dto.Citation;
import com.zhiwei.agent.chat.dto.FeedbackRequest;
import com.zhiwei.agent.chat.entity.ChatMessage;
import com.zhiwei.agent.chat.entity.Feedback;
import com.zhiwei.agent.chat.mapper.ChatMessageMapper;
import com.zhiwei.agent.chat.mapper.FeedbackMapper;
import com.zhiwei.agent.common.api.PageResult;
import com.zhiwei.agent.common.enums.MessageRole;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.common.util.Ids;
import com.zhiwei.agent.common.util.Texts;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * 答案反馈。用户在消息下点"有用 / 无用"，运营在后台筛选负面反馈并记录处理结果。
 */
@Service
public class FeedbackService {

    private final FeedbackMapper feedbackMapper;
    private final ChatMessageMapper messageMapper;
    /** 引用质量事件出口：差评 / 撤销差评要回传给知识服务。 */
    private final ChatEventPublisher events;
    /** 解析消息里保存的引用 JSON，取出被引用的文档 ID。 */
    private final ObjectMapper objectMapper;
    private final ConversationMapper conversationMapper;

    public FeedbackService(FeedbackMapper feedbackMapper, ChatMessageMapper messageMapper,
                           ChatEventPublisher events, ObjectMapper objectMapper,
                           ConversationMapper conversationMapper) {
        this.conversationMapper = conversationMapper;
        this.feedbackMapper = feedbackMapper;
        this.messageMapper = messageMapper;
        this.events = events;
        this.objectMapper = objectMapper;
    }

    /**
     * 同一条消息只保留一条反馈，重复提交视为修改。
     * 这样运营侧不会看到同一问题被反复刷屏。
     * <p>
     * 校验顺序：消息存在 → 是助手消息 → 评分合法 → 消息属于当前用户。
     * 修改已有反馈时把处理状态重置为待处理：用户改了评价，运营需要重新看一遍。
     * <p>
     * 并发：先锁住这条助手消息，同一条回答的评价串行执行——连点两次"踩"不会把差评计两次，
     * 两个请求同时首次评价也不会撞上唯一索引返回 500。
     */
    @Transactional(rollbackFor = Exception.class)
    public void submit(LoginUser user, FeedbackRequest request) {
        Long messageId = Ids.parse(request.messageId(), "messageId");
        if (messageMapper.lockForUpdate(messageId) == null) {
            throw BizException.notFound("消息不存在");
        }
        ChatMessage message = messageMapper.selectById(messageId);
        if (!MessageRole.ASSISTANT.name().equals(message.getRole())) {
            throw BizException.badRequest("只能评价助手回复");
        }
        // DTO 上的 @Min/@Max 只能限制在 -1~1，0 需要在这里单独排除
        if (request.rating() != 1 && request.rating() != -1) {
            throw BizException.badRequest("评分只能是 1 或 -1");
        }
        if (!message.getUserId().equals(user.id())) {
            throw BizException.forbidden("无权评价该消息");
        }

        Feedback existing = feedbackMapper.selectOne(Wrappers.<Feedback>lambdaQuery()
                .eq(Feedback::getMessageId, messageId)
                .last("LIMIT 1"));
        if (existing != null) {
            int previousRating = existing.getRating() == null ? 0 : existing.getRating();
            existing.setRating(request.rating());
            existing.setComment(Texts.truncate(request.comment(), 500));
            existing.setHandled(0);
            existing.setHandledAt(null);
            existing.setHandleNote(null);
            feedbackMapper.updateById(existing);
            // 评价变化要同步给知识服务：踩 -> 赞 撤销之前那次差评，赞 -> 踩 新增一次差评。
            // 重复点踩不重复累计，避免用户连点导致差评数虚高。
            publishRatingChange(message, previousRating, request.rating(), existing.getQuestion());
            return;
        }

        // 按雪花 ID 找这条回答之前最近的一条用户提问，SQL 见 ChatMessageMapper.xml
        // 用户消息与助手消息通常在同一秒落库，按 created_at 比较会漏掉；雪花 ID 单调递增，按 ID 找"之前最近的一条提问"
        ChatMessage question = messageMapper.selectOne(Wrappers.<ChatMessage>lambdaQuery()
                .eq(ChatMessage::getConversationId, message.getConversationId())
                .eq(ChatMessage::getRole, "USER")
                .lt(ChatMessage::getId, message.getId())
                .orderByDesc(ChatMessage::getId)
                .last("LIMIT 1"));

        // 提问和回答都存一份快照：运营看反馈时不需要再跨表查询，原消息被删除后也能看到上下文
        Feedback feedback = new Feedback();
        feedback.setMessageId(messageId);
        feedback.setConversationId(message.getConversationId());
        feedback.setUserId(user.id());
        feedback.setUsername(user.nickname() == null ? user.username() : user.nickname());
        feedback.setQuestion(question == null ? "" : Texts.truncate(question.getContent(), 500));
        feedback.setAnswerPreview(Texts.truncate(message.getContent(), 300));
        feedback.setRating(request.rating());
        feedback.setComment(Texts.truncate(request.comment(), 500));
        feedback.setHandled(0);
        // Feedback 没有继承 BaseEntity，创建时间需要手动设置
        feedback.setCreatedAt(LocalDateTime.now());
        feedbackMapper.insert(feedback);
        publishRatingChange(message, 0, request.rating(), feedback.getQuestion());
    }

    /**
     * 评价变化时发引用质量事件。
     * <p>
     * 只有"变差"与"变回好"才需要通知知识服务：0 -> -1 新增差评，-1 -> 1 撤销差评；
     * 其余组合（1 -> 1、-1 -> -1、1 -> 0）在文档指标上没有变化，不发消息。
     */
    private void publishRatingChange(ChatMessage message, int previous, int current, String question) {
        if (previous == current) {
            return;
        }
        java.util.List<String> documentIds = citedDocumentIds(message);
        if (documentIds.isEmpty()) {
            // 没有引用的回答被点踩：知识库里缺资料（而不是资料写得不好），上报为知识缺口。
            // 数据类工具回答的（额度、用量……）不算：点踩说明工具数据有问题，不是知识库缺资料
            if (current == -1 && !Boolean.TRUE.equals(message.getToolAnswered())) {
                Conversation conversation = conversationMapper.selectById(message.getConversationId());
                if (conversation != null && conversation.getKbId() != null) {
                    events.knowledgeGap(conversation.getKbId(), question, KnowledgeGapEvent.NEGATIVE);
                }
            }
            return;
        }
        if (current == -1) {
            events.citationNegative(String.valueOf(message.getId()),
                    String.valueOf(message.getConversationId()), message.getUserId(), documentIds);
        } else if (previous == -1) {
            events.citationNegativeRevoked(String.valueOf(message.getId()),
                    String.valueOf(message.getConversationId()), message.getUserId(), documentIds);
        }
    }

    /** 解析 chat_message.citations，取文档 ID 并去重；格式异常时返回空列表，不让历史脏数据阻塞评价。 */
    private java.util.List<String> citedDocumentIds(ChatMessage message) {
        if (!org.springframework.util.StringUtils.hasText(message.getCitations())) {
            return java.util.List.of();
        }
        try {
            return objectMapper.readValue(message.getCitations(), new TypeReference<java.util.List<Citation>>() {
                    }).stream()
                    .map(Citation::documentId)
                    .filter(java.util.Objects::nonNull)
                    .distinct()
                    .toList();
        } catch (Exception e) {
            return java.util.List.of();
        }
    }

    /** 运营侧反馈分页，按提交时间倒序；handled 为 null 时不过滤。 */
    public PageResult<FeedbackDto> page(long page, long size, Boolean handled) {
        var result = feedbackMapper.selectPage(new Page<>(page, size), Wrappers.<Feedback>lambdaQuery()
                .eq(handled != null, Feedback::getHandled, handled != null && handled ? 1 : 0)
                .orderByDesc(Feedback::getCreatedAt));
        return PageResult.of(result.getRecords().stream().map(this::toDto).toList(),
                result.getTotal(), page, size);
    }

    /**
     * 标记反馈已处理。重复处理会覆盖备注和处理时间。
     * note 最多保留 500 字（含省略号），与 handle_note 的 VARCHAR(500) 一致。
     *
     * @param operatorId 处理人 ID，没有用户上下文时为 null
     */
    public void handle(Long id, String note, Long operatorId) {
        Feedback feedback = feedbackMapper.selectById(id);
        if (feedback == null) {
            throw BizException.notFound("反馈不存在");
        }
        // 只更新处理相关的列：整行写回会把读到的旧评分覆盖到用户刚改的新评分上
        feedbackMapper.update(null, Wrappers.<Feedback>lambdaUpdate()
                .set(Feedback::getHandled, 1)
                .set(Feedback::getHandleNote, Texts.truncate(note, 500))
                .set(Feedback::getHandledBy, operatorId)
                .set(Feedback::getHandledAt, LocalDateTime.now())
                .eq(Feedback::getId, id));
    }

    /** 实体转 DTO，ID 转字符串；handled 由 TINYINT 转成布尔值。 */
    private FeedbackDto toDto(Feedback feedback) {
        return new FeedbackDto(
                String.valueOf(feedback.getId()),
                String.valueOf(feedback.getMessageId()),
                String.valueOf(feedback.getConversationId()),
                String.valueOf(feedback.getUserId()),
                feedback.getUsername(),
                feedback.getRating() == null ? 0 : feedback.getRating(),
                feedback.getComment(),
                feedback.getQuestion(),
                feedback.getAnswerPreview(),
                feedback.getHandled() != null && feedback.getHandled() == 1,
                feedback.getHandleNote(),
                feedback.getCreatedAt(),
                feedback.getHandledAt());
    }
}
