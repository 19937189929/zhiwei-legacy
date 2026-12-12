package com.zhiwei.agent.knowledge.controller;

import com.zhiwei.agent.knowledge.service.DocumentSecurityService;
import com.zhiwei.agent.knowledge.service.DocumentQueryService;
import com.zhiwei.agent.api.dto.DocumentHitDto;
import com.zhiwei.agent.api.dto.DocumentSummaryDto;
import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.security.RequirePermission;
import com.zhiwei.agent.knowledge.access.KnowledgeAccess;
import com.zhiwei.agent.common.api.PageQuery;
import com.zhiwei.agent.common.api.PageResult;
import com.zhiwei.agent.knowledge.dto.UploadResponse;
import com.zhiwei.agent.knowledge.search.DocumentSearchService;
import com.zhiwei.agent.knowledge.service.DocumentService;
import com.zhiwei.agent.knowledge.service.KnowledgeBaseService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 文档接口（用户端），需要登录：上传、列表、删除、重试解析、下载原文、全文检索。
 * <p>
 * 上传只负责落盘、入库、投递解析任务，立即返回 PENDING；解析结果由 Python 异步回调
 * {@link InternalKnowledgeController#ingestResult}，前端轮询列表看到状态变化。
 */
@Tag(name = "文档")
@RestController
public class DocumentController {

    private final DocumentService documentService;
    private final DocumentQueryService queryService;
    private final DocumentSecurityService securityService;
    private final KnowledgeBaseService knowledgeBaseService;
    private final DocumentSearchService searchService;
    private final KnowledgeAccess access;

    public DocumentController(DocumentService documentService,
                              DocumentQueryService queryService,
                              DocumentSecurityService securityService,
                              KnowledgeBaseService knowledgeBaseService,
                              DocumentSearchService searchService,
                              KnowledgeAccess access) {
        this.documentService = documentService;
        this.queryService = queryService;
        this.securityService = securityService;
        this.knowledgeBaseService = knowledgeBaseService;
        this.searchService = searchService;
        this.access = access;
    }

    /**
     * 某个知识库下的文档分页列表。
     *
     * @param status  可选，按状态过滤（PENDING / PROCESSING / READY / FAILED）
     * @param keyword 可选，按标题模糊匹配
     */
    @Operation(summary = "知识库内的文档分页")
    @GetMapping("/api/knowledge/bases/{kbId}/documents")
    @RequirePermission("knowledge:base:view")
    public ApiResult<PageResult<DocumentSummaryDto>> page(@PathVariable("kbId") Long kbId,
                                                          @Valid PageQuery query,
                                                          @RequestParam(value = "status", required = false) String status,
                                                          @RequestParam(value = "keyword", required = false) String keyword) {
        return ApiResult.ok(queryService.pageForUser(
                access.current(), kbId, status, keyword, query.getPage(), query.getSize()));
    }

    /**
     * 文档分页：传 kbId 查那个库；不传时默认查自己上传的全部文档，{@code scope=readable} 查可读的全部知识库
     * （工作台"最近文档"）。
     */
    @Operation(summary = "当前用户的文档分页")
    @GetMapping("/api/knowledge/documents")
    @RequirePermission("knowledge:base:view")
    public ApiResult<PageResult<DocumentSummaryDto>> myDocuments(
            @Valid PageQuery query,
            @RequestParam(value = "kbId", required = false) Long kbId,
            @RequestParam(value = "scope", required = false) String scope,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "keyword", required = false) String keyword) {
        AuthorizationDto who = access.current();
        if (kbId == null && "readable".equals(scope)) {
            return ApiResult.ok(queryService.pageReadable(who, status, keyword, query.getPage(), query.getSize()));
        }
        return ApiResult.ok(queryService.pageForUser(who, kbId, status, keyword, query.getPage(), query.getSize()));
    }

    /**
     * 上传一份文档（multipart 字段名 file）。
     * 校验扩展名白名单与大小上限，成功后投递解析任务；投递失败返回 502 并把文档标记为 FAILED。
     */
    @Operation(summary = "上传文档")
    @PostMapping(value = "/api/knowledge/bases/{kbId}/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @RequirePermission("knowledge:document:upload")
    public ApiResult<UploadResponse> upload(@PathVariable("kbId") Long kbId,
                                            @RequestPart("file") MultipartFile file,
                                            @RequestParam(value = "securityLevel", required = false) Integer securityLevel,
                                            @RequestParam(value = "replaceDocumentId", required = false) Long replaceDocumentId,
                                            @RequestParam(value = "expireAt", required = false)
                                            @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE_TIME)
                                            java.time.LocalDateTime expireAt) {
        return ApiResult.ok(documentService.upload(access.current(), kbId, file, securityLevel, replaceDocumentId, expireAt));
    }

    /** 删除文档：数据库软删立即生效，随后清理原文件、全文、ES 索引，并通知 Python 删向量。 */
    @Operation(summary = "删除文档")
    @DeleteMapping("/api/knowledge/documents/{id}")
    @RequirePermission("knowledge:document:delete")
    public ApiResult<Void> delete(@PathVariable("id") Long id) {
        documentService.delete(access.current(), id);
        return ApiResult.ok();
    }

    /** 手动重试解析：清零失败次数并重新投递任务。解析中的文档不允许重试。加密 PDF 可以同时提供打开密码。 */
    @Operation(summary = "重试解析文档")
    @PostMapping("/api/knowledge/documents/{id}/retry")
    @RequirePermission("knowledge:document:upload")
    public ApiResult<Void> retry(@PathVariable("id") Long id,
                                 @Valid @RequestBody(required = false) RetryRequest request) {
        documentService.retry(access.current(), id, request == null ? null : request.password());
        return ApiResult.ok();
    }

    /** @param password 加密 PDF 的打开密码，可为空 */
    public record RetryRequest(@jakarta.validation.constraints.Size(max = 128, message = "密码最多 128 个字符")
                               String password) {
    }

    /** 下载原始文件，文件名用 RFC 5987 编码，中文名在各浏览器都不会乱码。 */
    @Operation(summary = "下载原始文件")
    @GetMapping("/api/knowledge/documents/{id}/download")
    @RequirePermission("knowledge:document:download")
    public ResponseEntity<Resource> download(@PathVariable("id") Long id,
                                             HttpServletResponse response) {
        DocumentQueryService.Download download = queryService.download(access.current(), id);
        ContentDisposition disposition = ContentDisposition.attachment()
                .filename(download.fileName(), StandardCharsets.UTF_8)
                .build();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(download.resource());
    }

    /**
     * 生成预签名下载地址：前端拿到后直接向对象存储发起下载，大文件不经过 Java 服务。
     * 地址带签名且 10 分钟过期。
     */
    @Operation(summary = "生成预签名下载地址")
    @GetMapping("/api/knowledge/documents/{id}/presigned-url")
    @RequirePermission("knowledge:document:download")
    public ApiResult<PresignedUrl> presignedUrl(@PathVariable("id") Long id) {
        return ApiResult.ok(new PresignedUrl(queryService.presignedUrl(access.current(), id)));
    }

    /**
     * 预签名下载地址。
     *
     * @param url 带签名与有效期的对象存储地址
     */
    public record PresignedUrl(String url) {
    }

    /** level：1 公开 / 2 内部 / 3 机密。 */
    public record SecurityLevelRequest(@jakarta.validation.constraints.NotNull Integer level) {
    }

    /** expireAt 为空表示长期有效。 */
    public record ExpiryRequest(java.time.LocalDateTime expireAt) {
    }

    @Operation(summary = "版本历史")
    @GetMapping("/api/knowledge/documents/{id}/versions")
    @RequirePermission("knowledge:base:view")
    public ApiResult<List<DocumentSummaryDto>> versions(@PathVariable("id") Long id) {
        return ApiResult.ok(queryService.versions(access.current(), id));
    }

    @Operation(summary = "设置有效期")
    @PutMapping("/api/knowledge/documents/{id}/expiry")
    @RequirePermission("knowledge:document:upload")
    public ApiResult<DocumentSummaryDto> expiry(@PathVariable("id") Long id, @RequestBody ExpiryRequest request) {
        return ApiResult.ok(documentService.setExpiry(access.current(), id, request.expireAt()));
    }

    @Operation(summary = "调整文档密级")
    @PutMapping("/api/knowledge/documents/{id}/security-level")
    @RequirePermission("knowledge:document:classify")
    public ApiResult<DocumentSummaryDto> securityLevel(@PathVariable("id") Long id,
                                                      @Valid @RequestBody SecurityLevelRequest request) {
        return ApiResult.ok(securityService.changeLevel(access.current(), id, request.level()));
    }

    /**
     * 用户在自己的知识库范围内全文检索（ES）。
     * 不传 kbId 搜当前用户全部文档；传了 kbId 先校验归属，防止通过 kbId 搜到别人的文档。
     *
     * @param limit 返回条数，服务端会再夹到 1~20
     */
    @Operation(summary = "全文检索")
    @GetMapping("/api/knowledge/search")
    @RequirePermission("knowledge:base:view")
    public ApiResult<List<DocumentHitDto>> search(@RequestParam("keyword") String keyword,
                                                  @RequestParam(value = "kbId", required = false) Long kbId,
                                                  @RequestParam(value = "limit", defaultValue = "8") int limit) {
        AuthorizationDto who = access.current();
        return ApiResult.ok(searchService.search(keyword, scopeOf(who, kbId), limit, who.userId(),
                who.superAdmin() ? 3 : who.maxSecurityLevel()));
    }

    /**
     * 检索范围：指定了知识库就只查这一个（先校验读权限）；否则查"自己的 + 共享给自己的"全部知识库。
     */
    private List<Long> scopeOf(AuthorizationDto who, Long kbId) {
        if (kbId != null) {
            knowledgeBaseService.requireReadable(who, kbId);
            return List.of(kbId);
        }
        return knowledgeBaseService.readableIds(who);
    }
}
