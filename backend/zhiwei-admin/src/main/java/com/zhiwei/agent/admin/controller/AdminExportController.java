package com.zhiwei.agent.admin.controller;

import com.zhiwei.agent.common.security.RequirePermission;
import com.zhiwei.agent.admin.dto.CreateExportRequest;
import com.zhiwei.agent.admin.dto.ExportTaskView;
import com.zhiwei.agent.admin.service.ExportService;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.api.PageQuery;
import com.zhiwei.agent.common.api.PageResult;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.common.web.annotation.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;

/**
 * 异步导出接口：创建任务 → 轮询列表 → 完成后下载。
 */
@Tag(name = "运营-数据导出")
@RestController
@RequestMapping("/api/admin/exports")
public class AdminExportController {

    private final ExportService exportService;

    public AdminExportController(ExportService exportService) {
        this.exportService = exportService;
    }

    /** 创建用量导出任务，立即返回 PENDING 状态的任务。 */
    @Operation(summary = "创建用量导出任务")
    @PostMapping
    @RequirePermission("console:export:create")
    public ApiResult<ExportTaskView> create(@CurrentUser LoginUser admin,
                                            @Valid @RequestBody CreateExportRequest request) {
        return ApiResult.ok(exportService.create(admin.id(), request.start(), request.end()));
    }

    /** 导出任务列表。 */
    @Operation(summary = "导出任务分页")
    @GetMapping
    @RequirePermission("console:export:view")
    public ApiResult<PageResult<ExportTaskView>> page(@Valid PageQuery query) {
        return ApiResult.ok(exportService.page(query.getPage(), query.getSize()));
    }

    /**
     * 生成预签名下载地址：前端拿到 URL 直接向 MinIO 下载，导出文件不再经过运营后台。
     * 地址带签名，10 分钟过期。
     */
    @Operation(summary = "生成导出文件预签名地址")
    @GetMapping("/{id}/url")
    @RequirePermission("console:export:view")
    public ApiResult<PresignedUrl> presignedUrl(@PathVariable("id") Long id) {
        return ApiResult.ok(new PresignedUrl(exportService.presignedUrl(id)));
    }

    /**
     * 预签名下载地址。
     *
     * @param url 带签名与有效期的对象存储地址
     */
    public record PresignedUrl(String url) {
    }

    /**
     * 下载 CSV。直接返回文件流而不是 ApiResult 包装。
     * ContentDisposition 带上 UTF-8 编码的文件名（filename*），浏览器保存时文件名不会乱码。
     */
    @Operation(summary = "下载导出文件")
    @GetMapping("/{id}/download")
    @RequirePermission("console:export:view")
    public ResponseEntity<Resource> download(@PathVariable("id") Long id) {
        Resource resource = exportService.download(id);
        ContentDisposition disposition = ContentDisposition.attachment()
                .filename("usage-report-" + id + ".csv", StandardCharsets.UTF_8)
                .build();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .body(resource);
    }
}
