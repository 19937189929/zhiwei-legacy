package com.zhiwei.agent.user.controller;

import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.security.RequirePermission;
import com.zhiwei.agent.user.audit.Audited;
import com.zhiwei.agent.user.dto.SystemDtos.DeptLimitRequest;
import com.zhiwei.agent.user.dto.SystemDtos.QuotaOverview;
import com.zhiwei.agent.user.dto.SystemDtos.TenantPoolRequest;
import com.zhiwei.agent.user.service.TenantQuotaService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 企业内部的 Token 额度管控（/api/system/quota）。
 * 产品本身不计费，这里的上限是企业管理员给自己设的"预算闸门"：防止某个部门把企业接入的模型服务费用用超。
 */
@Tag(name = "额度管理")
@RestController
@RequestMapping("/api/system/quota")
public class QuotaController {

    private final TenantQuotaService tenantQuota;

    public QuotaController(TenantQuotaService tenantQuota) {
        this.tenantQuota = tenantQuota;
    }

    @Operation(summary = "企业总池与部门额度树（按数据范围裁剪）")
    @GetMapping("/overview")
    @RequirePermission("console:quota:view")
    public ApiResult<QuotaOverview> overview() {
        return ApiResult.ok(tenantQuota.overview());
    }

    @Operation(summary = "设置企业每月总额度（null 表示不限；只有全企业数据范围的管理员能改）")
    @PutMapping("/tenant")
    @RequirePermission("console:quota:edit")
    @Audited("设置企业总额度")
    public ApiResult<Void> setTenantPool(@Valid @RequestBody TenantPoolRequest request) {
        tenantQuota.setTenantPool(request.monthlyLimit());
        return ApiResult.ok();
    }

    @Operation(summary = "设置部门额度（null 取消单独限制）")
    @PutMapping("/depts/{deptId}")
    @RequirePermission("console:quota:edit")
    @Audited("分配部门额度")
    public ApiResult<Void> setDeptLimit(@PathVariable("deptId") Long deptId, @Valid @RequestBody DeptLimitRequest request) {
        tenantQuota.setDeptLimit(deptId, request.monthlyLimit());
        return ApiResult.ok();
    }
}
