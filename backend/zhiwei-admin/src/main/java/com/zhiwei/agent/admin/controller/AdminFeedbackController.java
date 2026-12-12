package com.zhiwei.agent.admin.controller;

import com.zhiwei.agent.common.security.RequirePermission;
import com.zhiwei.agent.admin.annotation.AuditLog;
import com.zhiwei.agent.api.dto.FeedbackDto;
import com.zhiwei.agent.api.dto.FeedbackHandleRequest;
import com.zhiwei.agent.api.feign.ChatInternalClient;
import com.zhiwei.agent.api.support.Results;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.api.PageQuery;
import com.zhiwei.agent.common.api.PageResult;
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

/**
 * 反馈处理接口，转发到对话服务。
 */
@Tag(name = "运营-反馈处理")
@RestController
@RequestMapping("/api/admin/feedback")
public class AdminFeedbackController {

    private final ChatInternalClient chatClient;

    public AdminFeedbackController(ChatInternalClient chatClient) {
        this.chatClient = chatClient;
    }

    /** 反馈分页；handled 为空看全部，false 只看待处理。 */
    @Operation(summary = "用户反馈分页")
    @GetMapping
    @RequirePermission("console:feedback:view")
    public ApiResult<PageResult<FeedbackDto>> page(@Valid PageQuery query,
                                                   @RequestParam(value = "handled", required = false) Boolean handled) {
        return ApiResult.ok(Results.call(() ->
                chatClient.pageFeedback(query.getPage(), query.getSize(), handled)));
    }

    /** 标记已处理并填写备注。处理人 ID 通过 Feign 拦截器透传的用户头传给对话服务。 */
    @AuditLog("处理用户反馈")
    @Operation(summary = "处理用户反馈")
    @PutMapping("/{id}/handle")
    @RequirePermission("console:feedback:handle")
    public ApiResult<Void> handle(@PathVariable("id") Long id, @Valid @RequestBody FeedbackHandleRequest request) {
        Results.call(() -> chatClient.handleFeedback(id, request));
        return ApiResult.ok();
    }
}
