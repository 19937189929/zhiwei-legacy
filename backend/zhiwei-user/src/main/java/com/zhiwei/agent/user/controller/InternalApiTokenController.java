package com.zhiwei.agent.user.controller;

import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.user.service.ApiTokenService;
import com.zhiwei.agent.user.service.ApiTokenService.Identity;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 个人访问令牌校验。调用方：AI 服务的 MCP 端点，收到外部 MCP 客户端的请求后先在这里换出用户身份。
 * 走 /internal，需要 X-Internal-Token，网关不对外暴露。令牌放在请求体里而不是 URL，避免进入访问日志。
 */
@Tag(name = "内部-账号服务")
@RestController
@RequestMapping("/internal/users/api-tokens")
public class InternalApiTokenController {

    private final ApiTokenService apiTokenService;

    public InternalApiTokenController(ApiTokenService apiTokenService) {
        this.apiTokenService = apiTokenService;
    }

    @Operation(summary = "校验个人访问令牌")
    @PostMapping("/verify")
    public ApiResult<Identity> verify(@RequestBody VerifyRequest request) {
        return ApiResult.ok(apiTokenService.verify(request.token()));
    }

    /** @param token 令牌原文 */
    public record VerifyRequest(@NotBlank String token) {
    }
}
