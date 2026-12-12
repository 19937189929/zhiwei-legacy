package com.zhiwei.agent.user.controller;

import org.springframework.web.bind.annotation.RequestParam;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.api.PageQuery;
import com.zhiwei.agent.common.api.PageResult;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.common.web.annotation.CurrentUser;
import com.zhiwei.agent.user.dto.NotificationView;
import com.zhiwei.agent.user.service.NotificationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 站内通知接口（用户端），只能读写自己的通知。
 */
@Tag(name = "站内通知")
@RestController
@RequestMapping("/api/notifications")
public class NotificationController {

    private final NotificationService notificationService;

    public NotificationController(NotificationService notificationService) {
        this.notificationService = notificationService;
    }

    /** 通知分页，未读在前。 */
    @Operation(summary = "通知分页")
    @GetMapping
    public ApiResult<PageResult<NotificationView>> page(@CurrentUser LoginUser user,
                                                        @Valid PageQuery query,
                                                        @RequestParam(value = "unread", required = false) Boolean unread) {
        // 只看未读必须在查询里筛选：前端对分页结果再过滤，条数、总数、页码都会对不上
        return ApiResult.ok(notificationService.page(user.id(), query.getPage(), query.getSize(),
                Boolean.TRUE.equals(unread)));
    }

    /** 未读数，前端定时轮询。 */
    @Operation(summary = "未读通知数")
    @GetMapping("/unread-count")
    public ApiResult<Long> unreadCount(@CurrentUser LoginUser user) {
        return ApiResult.ok(notificationService.unreadCount(user.id()));
    }

    /** 标记单条已读。 */
    @Operation(summary = "标记通知已读")
    @PutMapping("/{id}/read")
    public ApiResult<Void> markRead(@CurrentUser LoginUser user, @PathVariable("id") Long id) {
        notificationService.markRead(user.id(), id);
        return ApiResult.ok();
    }

    /** 全部标为已读。 */
    @Operation(summary = "全部标为已读")
    @PutMapping("/read-all")
    public ApiResult<Void> markAllRead(@CurrentUser LoginUser user) {
        notificationService.markAllRead(user.id());
        return ApiResult.ok();
    }
}
