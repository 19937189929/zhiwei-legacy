package com.zhiwei.agent.user.controller;

import com.zhiwei.agent.api.dto.LoginHistoryView;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.common.web.annotation.CurrentUser;
import com.zhiwei.agent.user.dto.ChangePasswordRequest;
import com.zhiwei.agent.user.dto.QuotaView;
import com.zhiwei.agent.user.dto.UpdateProfileRequest;
import com.zhiwei.agent.user.dto.UserProfile;
import com.zhiwei.agent.user.service.LoginAuditService;
import com.zhiwei.agent.user.service.QuotaService;
import com.zhiwei.agent.user.service.UserService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 当前登录用户的资料、密码与额度接口。
 */
@Tag(name = "账号")
@RestController
public class UserController {

    private final UserService userService;
    private final QuotaService quotaService;
    private final LoginAuditService loginAuditService;

    public UserController(UserService userService, QuotaService quotaService,
                          LoginAuditService loginAuditService) {
        this.userService = userService;
        this.quotaService = quotaService;
        this.loginAuditService = loginAuditService;
    }

    /** 当前用户资料，前端刷新页面后用它恢复登录态。 */
    @Operation(summary = "当前用户资料")
    @GetMapping("/api/users/me")
    public ApiResult<UserProfile> me(@CurrentUser LoginUser user) {
        return ApiResult.ok(userService.profile(user.id()));
    }

    /** 修改昵称、邮箱、头像，返回修改后的资料。 */
    @Operation(summary = "修改个人资料")
    @PutMapping("/api/users/me")
    public ApiResult<UserProfile> update(@CurrentUser LoginUser user,
                                         @Valid @RequestBody UpdateProfileRequest request) {
        return ApiResult.ok(userService.updateProfile(user.id(), request));
    }

    /**
     * 修改密码后所有刷新令牌都会被吊销，前端收到成功响应后应引导重新登录。
     */
    @Operation(summary = "修改密码")
    @PutMapping("/api/users/me/password")
    public ApiResult<Void> changePassword(@CurrentUser LoginUser user,
                                          @Valid @RequestBody ChangePasswordRequest request) {
        userService.changePassword(user.id(), request);
        return ApiResult.ok();
    }

    /** 本月额度与剩余量，剩余量由服务端计算。 */
    @Operation(summary = "本月额度")
    @GetMapping("/api/quota")
    public ApiResult<QuotaView> quota(@CurrentUser LoginUser user) {
        return ApiResult.ok(QuotaView.of(quotaService.snapshot(user.id())));
    }

    /**
     * 当前用户最近的登录记录，供用户自查异常登录。
     * 只返回自己的数据：用户 ID 来自令牌，不接受请求参数指定。
     */
    @Operation(summary = "我的登录记录")
    @GetMapping("/api/users/me/login-history")
    public ApiResult<List<LoginHistoryView>> loginHistory(
            @CurrentUser LoginUser user,
            @RequestParam(value = "limit", defaultValue = "10") int limit) {
        return ApiResult.ok(loginAuditService.history(user.id(), limit));
    }
}
