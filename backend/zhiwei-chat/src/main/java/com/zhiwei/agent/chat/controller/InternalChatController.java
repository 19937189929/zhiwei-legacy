package com.zhiwei.agent.chat.controller;

import com.zhiwei.agent.api.dto.ChatStatsDto;
import com.zhiwei.agent.api.dto.FeedbackDto;
import com.zhiwei.agent.api.dto.FeedbackHandleRequest;
import com.zhiwei.agent.api.dto.UsageRowDto;
import com.zhiwei.agent.api.dto.UserUsageDto;
import com.zhiwei.agent.chat.dto.ConversationView;
import com.zhiwei.agent.chat.service.ConversationService;
import com.zhiwei.agent.chat.service.FeedbackService;
import com.zhiwei.agent.chat.service.UsageService;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.api.PageResult;
import com.zhiwei.agent.common.context.UserContext;
import com.zhiwei.agent.common.jwt.LoginUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 服务间接口：运营看板、反馈处理与 Python Agent 的用量工具。
 * <p>
 * 路径前缀 /internal/chat，网关拒绝外部访问，服务端校验 X-Internal-Token。
 * 调用方：zhiwei-admin（Feign，ChatInternalClient）、ai-service（workspace_usage 工具）。
 */
@Tag(name = "内部-对话服务")
@RestController
@RequestMapping("/internal/chat")
public class InternalChatController {

    private final UsageService usageService;
    private final FeedbackService feedbackService;
    private final ConversationService conversationService;

    public InternalChatController(UsageService usageService, FeedbackService feedbackService,
                                  ConversationService conversationService) {
        this.usageService = usageService;
        this.feedbackService = feedbackService;
        this.conversationService = conversationService;
    }

    /**
     * 最近会话。调用方：Python Agent 的 recent_conversations 工具，回答"我最近问过什么"。
     * userId 来自对话请求（已鉴权），不接受模型给出的用户 ID。
     */
    @Operation(summary = "用户最近会话（Agent 工具）")
    @GetMapping("/users/{userId}/conversations")
    public ApiResult<List<ConversationView>> recentConversations(
            @PathVariable("userId") Long userId,
            @RequestParam(value = "limit", defaultValue = "5") int limit) {
        return ApiResult.ok(conversationService.recentOf(userId, limit));
    }

    /** 对话域统计，含近 days 天（1~90）的每日曲线，运营看板使用。 */
    @Operation(summary = "对话域统计")
    @GetMapping("/stats")
    public ApiResult<ChatStatsDto> stats(@RequestParam(value = "days", defaultValue = "14") int days) {
        return ApiResult.ok(usageService.stats(days));
    }

    /** 反馈分页；handled 为空时不过滤，true 只看已处理，false 只看待处理。 */
    @Operation(summary = "反馈分页")
    @GetMapping("/feedback")
    public ApiResult<PageResult<FeedbackDto>> feedback(@RequestParam("page") long page,
                                                       @RequestParam("size") long size,
                                                       @RequestParam(value = "handled", required = false) Boolean handled) {
        return ApiResult.ok(feedbackService.page(page, size, handled));
    }

    /** 标记反馈已处理并记录备注。处理人取自 Feign 透传的 X-User-Id（运营管理员）。 */
    @Operation(summary = "标记反馈已处理")
    @PutMapping("/feedback/{id}")
    public ApiResult<Void> handle(@PathVariable("id") Long id, @Valid @RequestBody FeedbackHandleRequest request) {
        LoginUser operator = UserContext.get();
        feedbackService.handle(id, request.note(), operator == null ? null : operator.id());
        return ApiResult.ok();
    }

    /** 指定用户近 days 天的用量与本月额度，Python 的 workspace_usage 工具调用。 */
    @Operation(summary = "指定用户的用量与额度")
    @GetMapping("/usage/{userId}")
    public ApiResult<UserUsageDto> userUsage(@PathVariable("userId") Long userId,
                                             @RequestParam(value = "days", defaultValue = "7") int days) {
        return ApiResult.ok(usageService.userUsage(userId, days));
    }

    /**
     * 起止日期内按天、按用户的用量明细，运营导出 CSV 使用。
     *
     * @param start 开始日期 yyyy-MM-dd（含）
     * @param end   结束日期 yyyy-MM-dd（含）
     */
    @Operation(summary = "按天按用户的用量明细")
    @GetMapping("/usage/rows")
    public ApiResult<List<UsageRowDto>> usageRows(@RequestParam("start") String start,
                                                  @RequestParam("end") String end) {
        return ApiResult.ok(usageService.usageRows(start, end));
    }
}
