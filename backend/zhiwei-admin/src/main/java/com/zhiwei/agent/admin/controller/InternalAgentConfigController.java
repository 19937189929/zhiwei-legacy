package com.zhiwei.agent.admin.controller;

import com.zhiwei.agent.admin.dto.AgentRuntimeConfig;
import com.zhiwei.agent.admin.service.AgentConfigService;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.context.TenantContext;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 服务间接口：AI 服务按企业拉取 Agent 运行配置。调用方必须携带 X-Internal-Token，网关已拒绝来自公网的 /internal 路径。
 */
@Tag(name = "内部-Agent 配置")
@RestController
@RequestMapping("/internal/agent-config")
public class InternalAgentConfigController {

    private final AgentConfigService agentConfigService;

    public InternalAgentConfigController(AgentConfigService agentConfigService) {
        this.agentConfigService = agentConfigService;
    }

    /** 企业运行配置；API 密钥是密文。查询在该企业的租户上下文里执行，拦截器再加一道 tenant_id 条件。 */
    @Operation(summary = "企业 Agent 运行配置")
    @GetMapping("/{tenantId}")
    public ApiResult<AgentRuntimeConfig> runtimeConfig(@PathVariable("tenantId") Long tenantId) {
        return ApiResult.ok(TenantContext.callAs(tenantId, () -> agentConfigService.runtimeConfig(tenantId)));
    }
}
