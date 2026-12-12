package com.zhiwei.agent.admin.controller;

import com.zhiwei.agent.common.security.RequirePermission;
import com.zhiwei.agent.admin.annotation.AuditLog;
import com.zhiwei.agent.api.dto.DocumentSummaryDto;
import com.zhiwei.agent.api.dto.ReindexResultDto;
import com.zhiwei.agent.api.feign.KnowledgeInternalClient;
import com.zhiwei.agent.api.support.Results;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.api.PageQuery;
import com.zhiwei.agent.common.api.PageResult;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 文档运维接口：跨用户查看文档、重建索引。全部转发到知识库服务的内部接口。
 */
@Tag(name = "运营-文档运维")
@RestController
@RequestMapping("/api/admin/documents")
public class AdminDocumentController {

    private final KnowledgeInternalClient knowledgeClient;

    public AdminDocumentController(KnowledgeInternalClient knowledgeClient) {
        this.knowledgeClient = knowledgeClient;
    }

    /**
     * 全平台文档分页。
     *
     * @param status  按解析状态过滤，如 FAILED；为空不过滤
     * @param keyword 文件名模糊匹配
     * @param kbId    只看某个知识库
     */
    @Operation(summary = "全平台文档分页")
    @GetMapping
    @RequirePermission("console:document:view")
    public ApiResult<PageResult<DocumentSummaryDto>> page(@Valid PageQuery query,
                                                          @RequestParam(value = "status", required = false) String status,
                                                          @RequestParam(value = "keyword", required = false) String keyword,
                                                          @RequestParam(value = "kbId", required = false) Long kbId) {
        return ApiResult.ok(Results.call(() ->
                knowledgeClient.pageDocuments(query.getPage(), query.getSize(), status, keyword, kbId)));
    }

    /** 用落盘全文重建单个 READY 文档的 ES 索引，常用于 ES 数据丢失或索引映射调整之后；不会重新解析文件。 */
    @AuditLog("重建文档索引")
    @Operation(summary = "重建单个文档的全文索引")
    @PostMapping("/{id}/reindex")
    @RequirePermission("console:document:reindex")
    public ApiResult<ReindexResultDto> reindex(@PathVariable("id") Long id) {
        return ApiResult.ok(Results.call(() -> knowledgeClient.reindex(id)));
    }

    /** 重建全部 READY 文档的 ES 索引，例如 ES 重建或分词器调整之后。 */
    @AuditLog("全量重建索引")
    @Operation(summary = "重建全部文档的全文索引")
    @PostMapping("/reindex-all")
    @RequirePermission("console:document:reindex")
    public ApiResult<ReindexResultDto> reindexAll() {
        return ApiResult.ok(Results.call(knowledgeClient::reindexAll));
    }
}
