package com.zhiwei.agent.user.controller;

import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.common.web.annotation.CurrentUser;
import com.zhiwei.agent.user.dto.ApiTokenDtos.Created;
import com.zhiwei.agent.user.dto.ApiTokenDtos.CreateRequest;
import com.zhiwei.agent.user.dto.ApiTokenDtos.View;
import com.zhiwei.agent.user.service.ApiTokenService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 个人访问令牌：在个人中心生成，填进 MCP 客户端（Claude Desktop、Cursor 等）的配置里，
 * 让外部 AI 助手以自己的身份和权限使用知识库工具。只能管理自己的令牌，用户 ID 一律取自登录态。
 */
@Tag(name = "账号")
@RestController
public class ApiTokenController {

    private final ApiTokenService apiTokenService;

    public ApiTokenController(ApiTokenService apiTokenService) {
        this.apiTokenService = apiTokenService;
    }

    @Operation(summary = "我的访问令牌")
    @GetMapping("/api/users/me/tokens")
    public ApiResult<List<View>> list(@CurrentUser LoginUser user) {
        return ApiResult.ok(apiTokenService.list(user.id()));
    }

    /** 令牌原文只在这次响应里出现，前端提示用户立即复制。 */
    @Operation(summary = "生成访问令牌")
    @PostMapping("/api/users/me/tokens")
    public ApiResult<Created> create(@CurrentUser LoginUser user, @Valid @RequestBody CreateRequest request) {
        return ApiResult.ok(apiTokenService.create(user.id(), request));
    }

    @Operation(summary = "删除访问令牌")
    @DeleteMapping("/api/users/me/tokens/{id}")
    public ApiResult<Void> revoke(@CurrentUser LoginUser user, @PathVariable("id") String id) {
        apiTokenService.revoke(user.id(), id);
        return ApiResult.ok();
    }
}
