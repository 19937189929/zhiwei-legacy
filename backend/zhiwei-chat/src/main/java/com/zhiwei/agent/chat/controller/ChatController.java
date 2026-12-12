package com.zhiwei.agent.chat.controller;

import com.zhiwei.agent.common.security.RequirePermission;
import com.zhiwei.agent.chat.dto.ChatRequest;
import com.zhiwei.agent.chat.service.ChatService;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.common.web.annotation.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 流式对话入口。
 * <p>
 * 使用 SseEmitter 而不是 WebFlux 的 Flux：主工程是 Spring MVC，
 * 引入响应式只会让线程模型混杂；SSE + 独立线程池已经足够。
 * Nginx 需要关闭该路径的缓冲（见 deploy/nginx）。
 */
@Tag(name = "对话")
@RestController
public class ChatController {

    private final ChatService chatService;

    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    /**
     * 发起一轮流式对话，返回 text/event-stream。
     * <p>
     * 限流、额度检查、会话归属校验失败时直接返回普通 JSON 错误（4xx），不会建立 SSE；
     * 一旦开始推流，后续失败通过 error 事件告知。事件协议见 {@link ChatService}。
     */
    @Operation(summary = "流式对话（SSE）")
    @PostMapping(value = "/api/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @RequirePermission("chat:message:send")
    public SseEmitter stream(@CurrentUser LoginUser user, @Valid @RequestBody ChatRequest request) {
        return chatService.stream(user, request);
    }
}
