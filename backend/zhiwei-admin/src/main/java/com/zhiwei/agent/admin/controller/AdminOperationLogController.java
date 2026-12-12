package com.zhiwei.agent.admin.controller;

import com.zhiwei.agent.common.security.RequirePermission;
import com.zhiwei.agent.admin.entity.OperationLog;
import com.zhiwei.agent.admin.service.OperationLogService;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.api.PageQuery;
import com.zhiwei.agent.common.api.PageResult;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 操作审计日志查询，只读。
 */
@Tag(name = "运营-操作审计")
@RestController
@RequestMapping("/api/admin/logs")
public class AdminOperationLogController {

    private final OperationLogService operationLogService;

    public AdminOperationLogController(OperationLogService operationLogService) {
        this.operationLogService = operationLogService;
    }

    /** 审计日志分页，按操作时间倒序。 */
    @Operation(summary = "操作审计日志分页")
    @GetMapping
    @RequirePermission("console:log:view")
    public ApiResult<PageResult<OperationLog>> page(@Valid PageQuery query) {
        return ApiResult.ok(operationLogService.page(query.getPage(), query.getSize()));
    }
}
