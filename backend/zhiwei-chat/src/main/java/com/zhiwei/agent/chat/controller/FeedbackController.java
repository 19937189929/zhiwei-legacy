package com.zhiwei.agent.chat.controller;

import com.zhiwei.agent.common.security.RequirePermission;
import com.zhiwei.agent.chat.dto.FeedbackRequest;
import com.zhiwei.agent.chat.dto.UsageOverview;
import com.zhiwei.agent.chat.service.FeedbackService;
import com.zhiwei.agent.chat.service.UsageService;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.common.web.annotation.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用户端的反馈与用量接口，需要登录。
 */
@Tag(name = "反馈与用量")
@RestController
public class FeedbackController {

    private final FeedbackService feedbackService;
    private final UsageService usageService;

    public FeedbackController(FeedbackService feedbackService, UsageService usageService) {
        this.feedbackService = feedbackService;
        this.usageService = usageService;
    }

    /** 评价一条助手回答；同一条消息重复评价视为修改，并重置为待处理。 */
    @Operation(summary = "评价助手回答")
    @PostMapping("/api/feedback")
    @RequirePermission("chat:conversation:view")
    public ApiResult<Void> submit(@CurrentUser LoginUser user, @Valid @RequestBody FeedbackRequest request) {
        feedbackService.submit(user, request);
        return ApiResult.ok();
    }

    /** 当前用户近 days 天（1~90）的用量，按天补齐，供"用量"页绘图。 */
    @Operation(summary = "当前用户的用量统计")
    @GetMapping("/api/usage")
    @RequirePermission("usage:view")
    public ApiResult<UsageOverview> usage(@CurrentUser LoginUser user,
                                          @RequestParam(value = "days", defaultValue = "14") int days) {
        return ApiResult.ok(usageService.overview(user.id(), days));
    }
}
