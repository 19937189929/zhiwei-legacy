package com.zhiwei.agent.admin.controller;

import com.zhiwei.agent.admin.dto.AgentConfigRequest;
import com.zhiwei.agent.admin.dto.AgentConfigView;
import com.zhiwei.agent.admin.dto.AgentProviderTestRequest;
import com.zhiwei.agent.admin.service.AgentConfigService;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.admin.annotation.AuditLog;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.common.security.RequirePermission;
import com.zhiwei.agent.common.web.annotation.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.util.List;

/**
 * 企业控制台的 Agent 配置：每家企业管理自己的提示词、检索参数和模型服务，互不影响。
 * 企业 ID 一律取自登录上下文，不接受前端传入。
 */
@Tag(name = "控制台-Agent 配置")
@RestController
@RequestMapping("/api/admin/agent-config")
public class AdminAgentController {

    private final AgentConfigService agentConfigService;

    public AdminAgentController(AgentConfigService agentConfigService) {
        this.agentConfigService = agentConfigService;
    }

    /** 本企业当前生效配置。 */
    @Operation(summary = "本企业当前生效的 Agent 配置")
    @GetMapping
    @RequirePermission("console:agent:view")
    public ApiResult<AgentConfigView> current() {
        return ApiResult.ok(agentConfigService.current(TenantContext.require()));
    }

    /** 保存为本企业的新版本，并通知 AI 服务立即生效。 */
    @AuditLog("更新 Agent 配置")
    @Operation(summary = "保存 Agent 配置为新版本")
    @PutMapping
    @RequirePermission("console:agent:edit")
    public ApiResult<AgentConfigView> save(@CurrentUser LoginUser admin,
                                           @Valid @RequestBody AgentConfigRequest request) {
        return ApiResult.ok(agentConfigService.save(TenantContext.require(), admin.id(), request));
    }

    /**
     * 测试模型服务能否连通：用正在编辑的地址、密钥、模型调一次对话接口和向量接口，不保存任何东西。
     * 需要编辑权限——它会用企业的密钥真实调用一次模型。
     */
    @Operation(summary = "测试模型服务连通性")
    @PostMapping("/test")
    @RequirePermission("console:agent:edit")
    public ApiResult<JsonNode> test(@Valid @RequestBody AgentProviderTestRequest request) {
        return ApiResult.ok(agentConfigService.testProvider(TenantContext.require(), request));
    }

    /** 本企业的历史版本，默认最近 10 个。 */
    @Operation(summary = "Agent 配置历史版本")
    @GetMapping("/history")
    @RequirePermission("console:agent:view")
    public ApiResult<List<AgentConfigView>> history(@RequestParam(value = "limit", defaultValue = "10") int limit) {
        return ApiResult.ok(agentConfigService.history(TenantContext.require(), limit));
    }
}
