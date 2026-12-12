package com.zhiwei.agent.user.controller;

import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.api.dto.LoginHistoryView;
import com.zhiwei.agent.api.dto.QuotaDeductRequest;
import com.zhiwei.agent.api.dto.QuotaReleaseRequest;
import com.zhiwei.agent.api.dto.QuotaReservationDto;
import com.zhiwei.agent.api.dto.QuotaReserveRequest;
import com.zhiwei.agent.api.dto.QuotaSettleRequest;
import com.zhiwei.agent.api.dto.StorageQuotaRequest;
import com.zhiwei.agent.api.dto.UserQuotaDto;
import com.zhiwei.agent.api.dto.UserStatsDto;
import com.zhiwei.agent.api.dto.UserSummaryDto;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.security.AuthorizationLoader;
import com.zhiwei.agent.common.util.Ids;
import com.zhiwei.agent.user.service.LoginAuditService;
import com.zhiwei.agent.user.service.NotificationService;
import com.zhiwei.agent.user.service.QuotaService;
import com.zhiwei.agent.user.service.UserService;
import com.zhiwei.agent.user.support.UserViews;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 服务间接口。调用方必须携带 X-Internal-Token，网关已拒绝来自公网的 /internal 路径。
 */
@Tag(name = "内部-账号服务")
@RestController
@RequestMapping("/internal/users")
public class InternalUserController {

    private final UserService userService;
    private final QuotaService quotaService;
    private final LoginAuditService loginAuditService;
    private final NotificationService notificationService;
    private final AuthorizationLoader authorizationLoader;
    private final com.zhiwei.agent.user.service.DeptService deptService;

    public InternalUserController(UserService userService, QuotaService quotaService,
                                  LoginAuditService loginAuditService, NotificationService notificationService,
                                  AuthorizationLoader authorizationLoader,
                                  com.zhiwei.agent.user.service.DeptService deptService) {
        this.deptService = deptService;
        this.userService = userService;
        this.quotaService = quotaService;
        this.loginAuditService = loginAuditService;
        this.notificationService = notificationService;
        this.authorizationLoader = authorizationLoader;
    }

    /**
     * 未读通知摘要。调用方：Python Agent 的 unread_notifications 工具，回答"我有什么新消息"。
     * userId 由 Python 从对话请求中取出（对话服务已鉴权），不接受模型给出的用户 ID。
     */
    @Operation(summary = "未读通知摘要")
    @GetMapping("/{id}/notifications/unread")
    public ApiResult<NotificationService.UnreadDigest> unreadNotifications(
            @PathVariable("id") Long id,
            @RequestParam(value = "limit", defaultValue = "5") int limit) {
        return ApiResult.ok(notificationService.unreadDigest(id, limit));
    }

    /** 单个用户概要，额度部分用 snapshot 计算，已按本月口径换算。调用方：运营后台。 */
    @Operation(summary = "用户概要")
    @GetMapping("/{id}")
    public ApiResult<UserSummaryDto> getUser(@PathVariable("id") Long id) {
        return ApiResult.ok(UserViews.toSummary(userService.requireUser(id), quotaService.snapshot(id)));
    }

    /** 额度快照。调用方：对话服务在每次提问前检查余额。 */
    @Operation(summary = "额度快照")
    @GetMapping("/quota/{id}")
    public ApiResult<UserQuotaDto> quota(@PathVariable("id") Long id) {
        return ApiResult.ok(quotaService.snapshot(id));
    }

    /** 按实际消耗记账，不受上限约束。调用方：对话服务在一轮回答完成后调用。 */
    @Operation(summary = "记录 Token 消耗")
    @PostMapping("/quota/deduct")
    public ApiResult<UserQuotaDto> deduct(@Valid @RequestBody QuotaDeductRequest request) {
        return ApiResult.ok(quotaService.deduct(Ids.parse(request.userId(), "userId"), request.tokens()));
    }

    /**
     * 预占存储额度。调用方：知识服务在上传对象存储前调用，文件大小写入 used_storage_bytes。
     * 判断与累加在同一条 UPDATE 里完成，并发上传不会一起超限。
     */
    @Operation(summary = "预占存储额度")
    @PostMapping("/{id}/storage/reserve")
    public ApiResult<Void> reserveStorage(@PathVariable("id") Long id,
                                          @Valid @RequestBody StorageQuotaRequest request) {
        quotaService.reserveStorage(id, request.bytes());
        return ApiResult.ok();
    }

    /** 释放存储额度。调用方：知识服务删除文档时调用，按文档大小归还。 */
    @Operation(summary = "释放存储额度")
    @PostMapping("/{id}/storage/release")
    public ApiResult<Void> releaseStorage(@PathVariable("id") Long id,
                                          @Valid @RequestBody StorageQuotaRequest request) {
        quotaService.releaseStorage(id, request.bytes());
        return ApiResult.ok();
    }

    /**
     * 预占 Token 额度。调用方在对话开始前调用，避免多个并发提问各自看到相同余额后一起超支。
     * 返回的 reservationId 在结算或释放时原样回传；reservedTokens 含本次预占。
     */
    @Operation(summary = "预占 Token 额度")
    @PostMapping("/quota/reserve")
    public ApiResult<QuotaReservationDto> reserveQuota(@Valid @RequestBody QuotaReserveRequest request) {
        Long userId = Ids.parse(request.userId(), "userId");
        String reservationId = quotaService.reserveTokens(userId, request.tokens());
        UserQuotaDto snapshot = quotaService.snapshot(userId);
        return ApiResult.ok(new QuotaReservationDto(request.userId(), reservationId,
                quotaService.reservedTokens(userId), snapshot.monthlyLimit(), snapshot.usedTokens()));
    }

    /** 结算预占并按实际消耗记账。即使实际值大于预占值也照实记录。 */
    @Operation(summary = "结算额度预占")
    @PostMapping("/quota/settle")
    public ApiResult<Void> settleQuota(@Valid @RequestBody QuotaSettleRequest request) {
        quotaService.settleReservation(Ids.parse(request.userId(), "userId"),
                request.reservationId(), request.tokens());
        return ApiResult.ok();
    }

    /** 释放预占，不记账。流式回答失败或用户取消时调用。 */
    @Operation(summary = "释放额度预占")
    @PostMapping("/quota/release")
    public ApiResult<Void> releaseQuota(@Valid @RequestBody QuotaReleaseRequest request) {
        quotaService.releaseReservation(Ids.parse(request.userId(), "userId"), request.reservationId());
        return ApiResult.ok();
    }

    /** 运营后台用户列表。 */
    @Operation(summary = "上级负责人（修订任务超期升级）")
    @GetMapping("/{id}/leader")
    public ApiResult<String> leader(@PathVariable("id") Long id) {
        Long leader = deptService.leaderOf(id);
        return ApiResult.ok(leader == null ? null : String.valueOf(leader));
    }

    @Operation(summary = "授权快照：权限码 + 数据范围")
    @GetMapping("/{id}/authorization")
    public ApiResult<AuthorizationDto> authorization(@PathVariable("id") Long id) {
        return ApiResult.ok(authorizationLoader.load(id));
    }

    @Operation(summary = "用户域统计")
    @GetMapping("/stats")
    public ApiResult<UserStatsDto> stats() {
        return ApiResult.ok(userService.stats());
    }

    /**
     * 指定用户最近的登录记录，运营看板排查异常登录使用。
     * 与用户端接口共用同一套视图，前端渲染逻辑可以复用。
     */
    @Operation(summary = "用户登录记录")
    @GetMapping("/{id}/login-history")
    public ApiResult<List<LoginHistoryView>> loginHistory(
            @PathVariable("id") Long id,
            @RequestParam(value = "limit", defaultValue = "20") int limit) {
        return ApiResult.ok(loginAuditService.history(id, limit));
    }
}
