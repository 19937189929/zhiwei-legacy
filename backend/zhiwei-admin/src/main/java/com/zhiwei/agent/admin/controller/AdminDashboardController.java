package com.zhiwei.agent.admin.controller;

import com.zhiwei.agent.common.security.RequirePermission;
import com.zhiwei.agent.admin.dto.DashboardView;
import com.zhiwei.agent.admin.service.DashboardService;
import com.zhiwei.agent.common.api.ApiResult;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 运营看板接口。
 */
@Tag(name = "运营-看板")
@RestController
@RequestMapping("/api/admin")
public class AdminDashboardController {

    private final DashboardService dashboardService;

    public AdminDashboardController(DashboardService dashboardService) {
        this.dashboardService = dashboardService;
    }

    /** 用户、知识库、对话三个域的统计与近 14 天曲线；部分上游不可用时仍返回 200。 */
    @Operation(summary = "运营看板数据")
    @GetMapping("/dashboard")
    @RequirePermission("console:dashboard:view")
    public ApiResult<DashboardView> dashboard() {
        return ApiResult.ok(dashboardService.load());
    }
}
