package com.zhiwei.agent.user.controller;

import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.user.dto.LoginRequest;
import com.zhiwei.agent.user.dto.LoginResponse;
import com.zhiwei.agent.user.dto.RegisterRequest;
import com.zhiwei.agent.user.service.AuthService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 认证接口。网关对这四个路径放行，其余全部要求 Bearer Token。
 */
@Tag(name = "认证")
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @Operation(summary = "注册并自动登录")
    @PostMapping("/register")
    public ApiResult<LoginResponse> register(@Valid @RequestBody RegisterRequest request,
                                             HttpServletResponse response) {
        return ApiResult.ok(authService.register(request, response));
    }

    @Operation(summary = "账号密码登录")
    @PostMapping("/login")
    public ApiResult<LoginResponse> login(@Valid @RequestBody LoginRequest request,
                                          HttpServletResponse response) {
        return ApiResult.ok(authService.login(request, response));
    }

    /**
     * 访问令牌过期后，前端拦截到 401 时自动调用。required = false：Cookie 不存在时交给 Service 返回统一的"令牌无效"错误，
     * 而不是由 Spring 抛出缺少参数的 400。
     */
    @Operation(summary = "用 HttpOnly Cookie 刷新访问令牌")
    @PostMapping("/refresh")
    public ApiResult<LoginResponse> refresh(
            @CookieValue(name = AuthService.REFRESH_COOKIE, required = false) String refreshToken,
            HttpServletResponse response) {
        return ApiResult.ok(authService.refresh(refreshToken, response));
    }

    @Operation(summary = "退出登录并吊销刷新令牌")
    @PostMapping("/logout")
    public ApiResult<Void> logout(
            @CookieValue(name = AuthService.REFRESH_COOKIE, required = false) String refreshToken,
            HttpServletResponse response) {
        authService.logout(refreshToken, response);
        return ApiResult.ok();
    }
}
