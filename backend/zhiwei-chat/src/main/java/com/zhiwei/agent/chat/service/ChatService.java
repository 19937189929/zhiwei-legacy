package com.zhiwei.agent.chat.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.zhiwei.agent.chat.bridge.AiAgentClient;
import com.zhiwei.agent.chat.dto.AgentStreamRequest;
import com.zhiwei.agent.chat.dto.ChatRequest;
import com.zhiwei.agent.chat.dto.Citation;
import com.zhiwei.agent.chat.entity.ChatMessage;
import com.zhiwei.agent.chat.entity.Conversation;
import com.zhiwei.agent.chat.mapper.ChatMessageMapper;
import com.zhiwei.agent.chat.mapper.ConversationMapper;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.context.UserContext;
import com.zhiwei.agent.common.enums.AgentMode;
import com.zhiwei.agent.common.enums.MessageRole;
import com.zhiwei.agent.common.enums.MessageStatus;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.common.redis.lock.DistributedLock;
import com.zhiwei.agent.common.util.Ids;
import com.zhiwei.agent.common.util.Texts;
import com.zhiwei.agent.common.util.TraceIds;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 对话编排：准入 → 写入提问与占位回答 → 透传 Python 的流 → 收尾。
 * <p>
 * 职责边界：
 * - Java：鉴权、限流、配额、会话与消息持久化、SSE 透传、异常兜底；
 * - Python：检索、工具调用、模型推理、内容生成。
 * <p>
 * 协作者各管一件事：限流 {@link ChatRateLimiter}、并发舱壁 {@link StreamBulkhead}、额度 {@link ChatQuotaGateway}、
 * 检索边界 {@link RestrictionsLoader}、单轮状态 {@link StreamSession}、落库记账 {@link AnswerRecorder}。
 * <p>
 * 流式协议（SSE）：
 * meta      Java 发出，告知前端会话与消息 ID
 * token     Python 发出，增量文本
 * step      Python 发出，Agent 工具执行进度
 * citations Python 发出，引用列表
 * usage     Python 发出，Token 与耗时
 * done      Java 发出，表示落库完成，前端可以结束 loading
 * error     Java 或 Python 发出，本次生成失败
 * <p>
 * 为什么 Java 在本地累积文本而不等 Python 回传全文：客户端中途断开时，已生成的部分仍需要落库。
 */
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);
    /** 单次 SSE 连接的最长存活时间，5 分钟；超过后触发 onTimeout，按失败落库。 */
    private static final long SSE_TIMEOUT_MILLIS = 300_000L;
    /** 会话锁的最长持有时间：略大于 SSE 超时，进程崩溃时也会自动释放。 */
    private static final Duration STREAM_LOCK_TTL = Duration.ofMinutes(6);
    /** 取多少条历史消息作为上下文。 */
    private static final int HISTORY_SIZE = 20;

    private final ConversationService conversationService;
    private final ChatMessageMapper messageMapper;
    private final ConversationMapper conversationMapper;
    private final TransactionTemplate transactionTemplate;
    private final AiAgentClient aiAgentClient;
    private final ChatRateLimiter rateLimiter;
    private final StreamBulkhead bulkhead;
    /** 同一会话同一时刻只允许一个回答在生成（跨实例），否则两轮回答会交错写入历史上下文。 */
    private final DistributedLock lock;
    private final ChatQuotaGateway quota;
    private final RestrictionsLoader restrictionsLoader;
    private final AnswerRecorder recorder;
    private final ObjectMapper objectMapper;
    /**
     * 收尾线程池（见 ChatInfrastructureConfig）：落库、记账、发 done/error。
     * 不在 Reactor 的回调线程里做这些阻塞操作，避免占住 WebClient 的事件循环线程。
     */
    private final ThreadPoolExecutor finalizeExecutor;

    public ChatService(ConversationService conversationService,
                       ChatMessageMapper messageMapper,
                       ConversationMapper conversationMapper,
                       TransactionTemplate transactionTemplate,
                       AiAgentClient aiAgentClient,
                       ChatRateLimiter rateLimiter,
                       StreamBulkhead bulkhead,
                       DistributedLock lock,
                       ChatQuotaGateway quota,
                       RestrictionsLoader restrictionsLoader,
                       AnswerRecorder recorder,
                       ObjectMapper objectMapper,
                       ThreadPoolExecutor chatFinalizeExecutor) {
        this.conversationService = conversationService;
        this.messageMapper = messageMapper;
        this.conversationMapper = conversationMapper;
        this.transactionTemplate = transactionTemplate;
        this.aiAgentClient = aiAgentClient;
        this.rateLimiter = rateLimiter;
        this.bulkhead = bulkhead;
        this.lock = lock;
        this.quota = quota;
        this.restrictionsLoader = restrictionsLoader;
        this.recorder = recorder;
        this.objectMapper = objectMapper;
        this.finalizeExecutor = chatFinalizeExecutor;
    }

    /**
     * 发起一轮流式对话。准入和写库阶段失败直接抛 BizException，由全局异常处理返回 JSON（此时还没有建立 SSE）；
     * 每一步失败都会归还之前拿到的资源（舱壁名额、会话锁、额度预占）。
     * <p>
     * 方法本身不阻塞：返回 SseEmitter 后 Tomcat 请求线程即被释放，后续事件由 Reactor 线程推送。
     */
    public SseEmitter stream(LoginUser user, ChatRequest request) {
        String question = request.question().strip();
        // 抗压链路在服务内的第一道：AI 服务熔断中直接失败，不写库、不预占额度、不建立 SSE
        if (aiAgentClient.isOpen()) {
            throw new BizException(ErrorCode.SERVICE_UNAVAILABLE, "AI 服务繁忙，已触发熔断保护，请稍后再试");
        }
        rateLimiter.check(user.id());
        // 并发舱壁：限制"同时在跑"的流数量（令牌桶只能限制发起频率）
        bulkhead.acquire(user.id());

        Conversation conversation;
        Restrictions restrictions;
        DistributedLock.Handle conversationLock = null;
        String reservationId = null;
        Long assistantId;
        AgentMode mode;
        List<AgentStreamRequest.HistoryMessage> history;
        try {
            // 先解析会话再查额度：会话不存在或不属于当前用户时应该返回 404/403，而不是额度错误
            conversation = resolveConversation(user, request, question);
            restrictions = restrictionsLoader.load(user, conversation);
            conversationLock = lock.tryLock("chat-stream:" + conversation.getId(), STREAM_LOCK_TTL)
                    .orElseThrow(() -> new BizException(ErrorCode.CONFLICT, "该会话正在生成回答，请等待完成后再提问"));
            // 提问前预占额度：并发提问时多个请求都能看到"还有余额"，只有预占能阻止它们同时放行
            reservationId = quota.reserve(user.id(), question);
            // 本次请求显式指定的模式优先，否则沿用会话创建时的模式
            mode = AgentMode.of(Texts.isBlank(request.mode()) ? conversation.getMode() : request.mode());
            // 历史要在插入本轮用户消息之前取，否则当前问题会在 history 和 question 里各出现一次
            history = conversationService.recentHistory(conversation.getId(), HISTORY_SIZE);
            assistantId = insertTurn(user, conversation, question);
        } catch (RuntimeException e) {
            if (conversationLock != null) {
                conversationLock.close();
            }
            bulkhead.release(user.id());
            quota.release(user.id(), reservationId);
            throw e;
        }

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MILLIS);
        StreamSession session = new StreamSession(user, conversation, assistantId, question, restrictions,
                reservationId, emitter, conversationLock);
        try {
            send(emitter, "meta", new MetaPayload(String.valueOf(conversation.getId()), String.valueOf(assistantId),
                    mode.name(), conversation.getTitle()));
        } catch (IOException e) {
            // meta 都发不出去：客户端在建立连接后立刻断开了，不再调用 Python；占位消息照常收尾成失败
            finish(session, MessageStatus.FAILED, "连接已断开");
            return emitter;
        }

        AgentStreamRequest payload = new AgentStreamRequest(
                String.valueOf(conversation.getId()), String.valueOf(assistantId),
                String.valueOf(user.id()), String.valueOf(user.tenantId()),
                restrictions.knowledgeBaseIdFor(conversation), question, mode.name(), history,
                List.copyOf(restrictions.excluded()), restrictions.knowledgeBaseIds());
        // requestId 必须在这里从 MDC 取出再显式传入：subscribe 之后的回调运行在 Reactor 线程上，那里没有请求的 MDC
        String requestId = MDC.get(TraceIds.REQUEST_ID);
        Disposable subscription = aiAgentClient.stream(payload, requestId).subscribe(
                event -> handleEvent(session, event),
                error -> {
                    log.warn("agent stream failed conversation={}", conversation.getId(), error);
                    finish(session, MessageStatus.FAILED, readableError(error));
                },
                // 正常结束时若中途收到过 Python 的 error 事件，仍按失败收尾
                () -> finish(session, session.upstreamError() == null ? MessageStatus.DONE : MessageStatus.FAILED,
                        session.upstreamError()));
        session.attachUpstream(subscription);

        // onCompletion 在 emitter 完成后总会回调，包括我们自己调用 complete() 的情况，只有"非我方主动结束"才视为客户端断开
        emitter.onCompletion(() -> {
            if (!session.isFinished()) {
                finish(session, MessageStatus.FAILED, "客户端已断开");
            }
        });
        emitter.onTimeout(() -> finish(session, MessageStatus.FAILED, "生成超时"));
        emitter.onError(e -> finish(session, MessageStatus.FAILED, "连接异常"));
        return emitter;
    }

    /** 没有传会话 ID 时新建会话（标题取自问题）；传了则校验归属，归档会话（知识库已删除）不能继续提问。 */
    private Conversation resolveConversation(LoginUser user, ChatRequest request, String question) {
        Long conversationId = Ids.parseQuietly(request.conversationId());
        if (conversationId == null) {
            return conversationService.createForQuestion(user.id(), Ids.parseQuietly(request.kbId()), question,
                    AgentMode.of(request.mode()));
        }
        return conversationService.requireActive(user.id(), conversationId);
    }

    /**
     * 本轮提问、助手占位消息、会话计数在一个事务里：原来三次各自提交，第二步失败时会话里留下一条没有回答的提问。
     * 助手消息先以 STREAMING 占位：拿到 ID 才能在 meta 事件里告诉前端，内容在收尾时一次性回写。
     *
     * @return 占位的助手消息 ID
     */
    private Long insertTurn(LoginUser user, Conversation conversation, String question) {
        ChatMessage userMessage = newMessage(user, conversation, MessageRole.USER, question, MessageStatus.DONE);
        ChatMessage placeholder = newMessage(user, conversation, MessageRole.ASSISTANT, "", MessageStatus.STREAMING);
        long now = System.currentTimeMillis();
        transactionTemplate.executeWithoutResult(status -> {
            messageMapper.insert(userMessage);
            messageMapper.insert(placeholder);
            conversationMapper.touch(conversation.getId(), 2, now);
        });
        // 同步修改内存对象，meta 之后的逻辑拿到一致的数据，不再查库
        conversation.setMessageCount((conversation.getMessageCount() == null ? 0 : conversation.getMessageCount()) + 2);
        conversation.setLastMessageAt(now);
        return placeholder.getId();
    }

    private static ChatMessage newMessage(LoginUser user, Conversation conversation, MessageRole role, String content,
                                          MessageStatus status) {
        ChatMessage message = new ChatMessage();
        message.setConversationId(conversation.getId());
        message.setUserId(user.id());
        message.setRole(role.name());
        message.setContent(content);
        message.setStatus(status.name());
        return message;
    }

    /**
     * 处理 Python 推来的单个事件：需要落库的数据先记到 session，再转发给前端。
     * 同一订阅的事件在 Reactor 线程上按顺序串行到达；单个事件解析失败只记日志，不中断整条流。
     */
    private void handleEvent(StreamSession session, ServerSentEvent<String> event) {
        // SSE 规范里没有 event 字段的消息默认名为 message
        String name = event.event() == null ? "message" : event.event();
        String data = event.data();
        if (data == null || session.isFinished()) {
            return;
        }
        try {
            switch (name) {
                case "token" -> {
                    session.appendDelta(objectMapper.readTree(data).path("delta").asString(""));
                    forward(session, name, data);
                }
                case "citations" -> {
                    List<Citation> incoming = objectMapper.readValue(data,
                            objectMapper.getTypeFactory().constructCollectionType(List.class, Citation.class));
                    List<Citation> allowed = session.replaceCitations(incoming);
                    forward(session, name, allowed.size() == incoming.size() ? data : objectMapper.writeValueAsString(allowed));
                }
                case "usage" -> {
                    JsonNode node = objectMapper.readTree(data);
                    session.recordUsage(new StreamSession.Usage(node.path("tokensIn").asLong(0),
                            node.path("tokensOut").asLong(0), node.path("latencyMs").asLong(0),
                            node.path("model").asString(null), node.path("toolAnswered").asBoolean(false)));
                    forward(session, name, data);
                }
                case "error" -> {
                    // 只记录，不在这里收尾：Python 发完 error 后会正常结束流，由 onComplete 统一收尾，避免竞争。
                    // 不转发：最终的 error 事件由收尾统一发出，前端只收到一个结束信号
                    session.recordUpstreamError(objectMapper.readTree(data).path("message").asString("生成失败"));
                }
                case "done", "meta" -> {
                    // 由 Java 统一发出，避免前端收到两个结束信号
                }
                // 未识别的事件（含 step）直接转发，Python 新增事件类型时 Java 不必同步改动
                default -> forward(session, name, data);
            }
        } catch (Exception e) {
            log.warn("bad agent event name={} data={}", name, Texts.truncate(data, 200), e);
        }
    }

    private void forward(StreamSession session, String name, String data) {
        try {
            send(session.emitter(), name, data);
        } catch (IOException | IllegalStateException e) {
            // 客户端断开（IOException）或 emitter 已超时完成（IllegalStateException）：继续读流没有意义，收尾并保存已生成的部分
            log.info("sse client gone conversation={}: {}", session.conversation().getId(), e.getMessage());
            finish(session, MessageStatus.FAILED, "客户端已断开");
        }
    }

    /** 发送一个 SSE 事件；字符串视为已经是 JSON，原样发送，其他对象先序列化。 */
    private void send(SseEmitter emitter, String name, Object data) throws IOException {
        String text = data instanceof String s ? s : objectMapper.writeValueAsString(data);
        emitter.send(SseEmitter.event().name(name).data(text));
    }

    /**
     * 结束本轮对话：归还资源、取消上游、落库记账、给前端发最终事件、关闭 SSE。
     * <p>
     * 可能同时触发它的来源有：Python 流正常结束、流异常、转发时发现客户端断开、emitter 超时 / 出错 / 完成回调，
     * 分布在 Reactor 线程和 Tomcat 线程上。{@link StreamSession#tryFinish()} 的 CAS 保证收尾只执行一次，
     * 否则会重复记账、重复释放舱壁名额。
     */
    private void finish(StreamSession session, MessageStatus requested, String error) {
        if (!session.tryFinish()) {
            return;
        }
        bulkhead.release(session.user().id());
        session.releaseConversationLock();
        session.cancelUpstream();
        // 落库和记账都是阻塞 IO，交给收尾线程池；那里没有请求上下文，显式带上用户与租户，
        // 否则 SQL 没有租户条件、用量插入缺 tenant_id、Feign 释放额度也不带租户头
        finalizeExecutor.execute(withRequestContext(session.user(), () -> {
            AnswerOutcome outcome = AnswerOutcome.of(requested, error, session.content());
            boolean recorded;
            try {
                recorded = recorder.record(session, outcome);
            } catch (Exception e) {
                log.error("persist assistant message failed id={}", session.messageId(), e);
                recorded = false;
            }
            // 先落库再发结束事件：前端收到 done 后可能立刻刷新会话详情，此时库里必须已经是最终内容。
            // 落库失败时不能发 done——页面显示成功、刷新后却是空的
            if (!recorded && outcome.succeeded()) {
                outcome = AnswerOutcome.failed("回答保存失败，请重新提问");
            }
            sendFinalEvent(session, outcome);
        }));
    }

    private void sendFinalEvent(StreamSession session, AnswerOutcome outcome) {
        try {
            if (outcome.succeeded()) {
                send(session.emitter(), "done", Map.of(
                        "messageId", String.valueOf(session.messageId()),
                        "conversationId", String.valueOf(session.conversation().getId())));
            } else {
                send(session.emitter(), "error", Map.of("message", outcome.error()));
            }
        } catch (Exception ignored) {
            // 客户端已经断开，无需再回写
        }
        try {
            session.emitter().complete();
        } catch (Exception ignored) {
            // 已经完成
        }
    }

    /** 在执行线程上还原用户与租户上下文，结束后清理，防止线程复用串号。 */
    private static Runnable withRequestContext(LoginUser user, Runnable task) {
        return () -> {
            UserContext.set(user);
            TenantContext.set(user.tenantId());
            try {
                task.run();
            } finally {
                UserContext.clear();
                TenantContext.clear();
            }
        };
    }

    /**
     * 把调用 Python 失败的异常转成给用户看的文案：沿 cause 链找到最底层异常取其 message，
     * 通常是"Connection refused"、超时等根因；current.getCause() != current 防止自引用死循环。
     */
    private static String readableError(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return Texts.truncate(message == null ? "AI 服务暂时不可用" : message, 300);
    }

    /**
     * meta 事件内容，流开始时发给前端。ID 用字符串，避免 JS 的 Number 精度丢失。
     *
     * @param conversationId 会话 ID，新建会话时前端靠它更新路由
     * @param messageId      助手消息 ID
     * @param mode           本轮实际使用的模式
     * @param title          会话标题，新建会话时用于更新侧边栏
     */
    private record MetaPayload(String conversationId, String messageId, String mode, String title) {
    }
}
