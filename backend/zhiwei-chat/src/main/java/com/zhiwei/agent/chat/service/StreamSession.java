package com.zhiwei.agent.chat.service;

import com.zhiwei.agent.chat.dto.Citation;
import com.zhiwei.agent.chat.entity.Conversation;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.common.redis.lock.DistributedLock;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 单轮流式对话的状态，在 Tomcat 线程、Reactor 线程、收尾线程之间共享。
 * <p>
 * 状态只能通过方法改变：累积内容、替换引用、记录用量、进入收尾。跨线程可见的字段用 volatile / 原子类 / 并发集合；
 * 回答全文的追加与读取加锁——收尾可能由 Tomcat 线程（客户端断开）触发，此时 Reactor 线程可能还在追加最后一段。
 */
final class StreamSession {

    /**
     * Python usage 事件的内容。
     *
     * @param tokensIn  输入 Token 数（问题 + 历史 + 检索片段 + 提示词）
     * @param tokensOut 输出 Token 数
     * @param latencyMs Python 侧从收到请求到生成结束的耗时（毫秒）
     * @param model     实际使用的模型名，离线模式下为本地模型标识
     * @param toolAnswered 回答的数据来自数据类工具（额度、用量、文档状态……），没有引用也不是知识缺口
     */
    record Usage(long tokensIn, long tokensOut, long latencyMs, String model, boolean toolAnswered) {
        /** 没有收到 usage 事件：全部为 0，不扣额度。 */
        static final Usage NONE = new Usage(0, 0, 0, null, false);

        Usage(long tokensIn, long tokensOut, long latencyMs, String model) {
            this(tokensIn, tokensOut, latencyMs, model, false);
        }

        long totalTokens() {
            return tokensIn + tokensOut;
        }
    }

    private final LoginUser user;
    private final Conversation conversation;
    /** 占位的助手消息 ID，即 chat_message.id。 */
    private final Long messageId;
    private final String question;
    private final Restrictions restrictions;
    /** 本轮预占的额度句柄；账号服务降级时为 null。 */
    private final String reservationId;
    private final SseEmitter emitter;
    private final DistributedLock.Handle conversationLock;

    private final StringBuilder content = new StringBuilder();
    /** 以 Python 最后一次 citations 事件为准（每次都是完整列表）。 */
    private final List<Citation> citations = new CopyOnWriteArrayList<>();
    private final AtomicBoolean finished = new AtomicBoolean(false);
    /** 到 Python 的订阅句柄；收尾时取消，Python 侧随之停止生成。 */
    private final AtomicReference<Disposable> upstream = new AtomicReference<>();
    private volatile Usage usage = Usage.NONE;
    /** Python 发过的 error 事件内容；为空表示上游没有报错。 */
    private volatile String upstreamError;

    StreamSession(LoginUser user, Conversation conversation, Long messageId, String question,
                  Restrictions restrictions, String reservationId, SseEmitter emitter,
                  DistributedLock.Handle conversationLock) {
        this.user = Objects.requireNonNull(user);
        this.conversation = Objects.requireNonNull(conversation);
        this.messageId = Objects.requireNonNull(messageId);
        this.question = question;
        this.restrictions = Objects.requireNonNull(restrictions);
        this.reservationId = reservationId;
        this.emitter = Objects.requireNonNull(emitter);
        this.conversationLock = conversationLock;
    }

    // ------------------------------------------------------------------ 生成过程中（Reactor 线程）

    void appendDelta(String delta) {
        if (delta == null || delta.isEmpty() || finished.get()) {
            return;
        }
        synchronized (content) {
            content.append(delta);
        }
    }

    /** 用一次 citations 事件整体替换引用，越权的引用被过滤掉；返回实际保留的引用。 */
    List<Citation> replaceCitations(List<Citation> incoming) {
        List<Citation> allowed = incoming.stream().filter(restrictions::allows).toList();
        citations.clear();
        citations.addAll(allowed);
        return allowed;
    }

    void recordUsage(Usage usage) {
        this.usage = Objects.requireNonNull(usage);
    }

    void recordUpstreamError(String error) {
        this.upstreamError = error;
    }

    // ------------------------------------------------------------------ 收尾

    /** 抢占收尾权：无论哪个回调先到，只有第一个返回 true，保证落库、记账、释放资源恰好一次。 */
    boolean tryFinish() {
        return finished.compareAndSet(false, true);
    }

    boolean isFinished() {
        return finished.get();
    }

    /**
     * 挂上到 Python 的订阅。订阅建立前流就可能已经结束（首个事件转发时发现客户端已断开），
     * 所以挂上后再检查一次：已经收尾就立即取消，否则 Python 会继续生成一个没人要的回答。
     */
    void attachUpstream(Disposable subscription) {
        upstream.set(subscription);
        if (finished.get()) {
            subscription.dispose();
        }
    }

    /** 取消到 Python 的连接；流正常结束时 dispose 一个已完成的订阅没有副作用。 */
    void cancelUpstream() {
        Disposable subscription = upstream.get();
        if (subscription != null) {
            subscription.dispose();
        }
    }

    void releaseConversationLock() {
        if (conversationLock != null) {
            conversationLock.close();
        }
    }

    // ------------------------------------------------------------------ 读取

    LoginUser user() {
        return user;
    }

    Conversation conversation() {
        return conversation;
    }

    Long messageId() {
        return messageId;
    }

    String question() {
        return question;
    }

    Restrictions restrictions() {
        return restrictions;
    }

    String reservationId() {
        return reservationId;
    }

    SseEmitter emitter() {
        return emitter;
    }

    Usage usage() {
        return usage;
    }

    String upstreamError() {
        return upstreamError;
    }

    String content() {
        synchronized (content) {
            return content.toString();
        }
    }

    List<Citation> citations() {
        return List.copyOf(citations);
    }

    /** 被引用的文档（去重、保持顺序）。 */
    List<String> citedDocumentIds() {
        return citations.stream().map(Citation::documentId).filter(Objects::nonNull).distinct().toList();
    }

    /**
     * 绑定了知识库、知识库可检索、回答却没有任何引用：知识库里缺这方面的资料。
     * 数据类工具回答的问题（"我的额度还剩多少"）没有引用是正常的，不算。
     */
    boolean isKnowledgeGap() {
        return citations.isEmpty() && !usage.toolAnswered() && restrictions.searches(conversation);
    }
}
