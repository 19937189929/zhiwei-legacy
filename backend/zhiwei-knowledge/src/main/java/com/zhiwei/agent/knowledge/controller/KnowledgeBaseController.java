package com.zhiwei.agent.knowledge.controller;

import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.security.RequirePermission;
import com.zhiwei.agent.knowledge.access.KnowledgeAccess;
import com.zhiwei.agent.knowledge.dto.KnowledgeBaseRequest;
import com.zhiwei.agent.knowledge.dto.KnowledgeBaseView;
import com.zhiwei.agent.knowledge.dto.VisibilityRequest;
import com.zhiwei.agent.knowledge.service.KnowledgeBaseService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 知识库管理接口（用户端），经网关以 /api/knowledge/bases 暴露。
 * 功能权限用 {@link RequirePermission} 声明；能否读写某一个具体的知识库（共享、管理者）由 {@link KnowledgeAccess} 判断。
 */
@Tag(name = "知识库")
@RestController
@RequestMapping("/api/knowledge/bases")
public class KnowledgeBaseController {

    private final KnowledgeBaseService knowledgeBaseService;
    private final KnowledgeAccess access;
    private final com.zhiwei.agent.knowledge.service.DocumentService documentService;

    public KnowledgeBaseController(KnowledgeBaseService knowledgeBaseService, KnowledgeAccess access,
                                   com.zhiwei.agent.knowledge.service.DocumentService documentService) {
        this.documentService = documentService;
        this.knowledgeBaseService = knowledgeBaseService;
        this.access = access;
    }

    @Operation(summary = "知识库列表：全部 / 我创建的 / 共享给我的")
    @GetMapping
    @RequirePermission("knowledge:base:view")
    public ApiResult<List<KnowledgeBaseView>> list(@RequestParam(value = "scope", defaultValue = "all") String scope) {
        return ApiResult.ok(knowledgeBaseService.list(access.current(), scope));
    }

    @Operation(summary = "创建知识库")
    @PostMapping
    @RequirePermission("knowledge:base:create")
    public ApiResult<KnowledgeBaseView> create(@Valid @RequestBody KnowledgeBaseRequest request) {
        return ApiResult.ok(knowledgeBaseService.create(access.current(), request));
    }

    @Operation(summary = "知识库详情")
    @GetMapping("/{id}")
    @RequirePermission("knowledge:base:view")
    public ApiResult<KnowledgeBaseView> get(@PathVariable("id") Long id) {
        return ApiResult.ok(knowledgeBaseService.get(access.current(), id));
    }

    @Operation(summary = "修改知识库")
    @PutMapping("/{id}")
    @RequirePermission("knowledge:base:edit")
    public ApiResult<KnowledgeBaseView> update(@PathVariable("id") Long id,
                                               @Valid @RequestBody KnowledgeBaseRequest request) {
        return ApiResult.ok(knowledgeBaseService.update(access.current(), id, request));
    }

    @Operation(summary = "修改知识库可见性（共享）")
    @PutMapping("/{id}/visibility")
    @RequirePermission("knowledge:base:share")
    public ApiResult<KnowledgeBaseView> visibility(@PathVariable("id") Long id,
                                                   @Valid @RequestBody VisibilityRequest request) {
        return ApiResult.ok(knowledgeBaseService.changeVisibility(access.current(), id, request.visibility()));
    }

    @Operation(summary = "删除知识库")
    @DeleteMapping("/{id}")
    @RequirePermission("knowledge:base:delete")
    public ApiResult<Void> delete(@PathVariable("id") Long id) {
        documentService.deleteKnowledgeBase(access.current(), id);
        return ApiResult.ok();
    }
}
