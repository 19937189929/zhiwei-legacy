package com.zhiwei.agent.knowledge.controller;

import com.zhiwei.agent.knowledge.service.DocumentSecurityService;
import com.zhiwei.agent.knowledge.service.DocumentIndexService;
import com.zhiwei.agent.knowledge.service.DocumentIngestService;
import com.zhiwei.agent.knowledge.service.DocumentQueryService;
import com.zhiwei.agent.api.dto.RestrictedDocumentsDto;
import com.zhiwei.agent.api.dto.SearchScopeDto;
import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.context.UserContext;
import com.zhiwei.agent.common.security.AuthorizationService;
import com.zhiwei.agent.common.security.DataScopeFilter;
import com.zhiwei.agent.knowledge.access.KnowledgeAccess;
import com.zhiwei.agent.api.dto.DocumentHitDto;
import com.zhiwei.agent.api.dto.DocumentSearchRequest;
import com.zhiwei.agent.api.dto.DocumentSummaryDto;
import com.zhiwei.agent.api.dto.KnowledgeBaseSummaryDto;
import com.zhiwei.agent.api.dto.KnowledgeStatsDto;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.api.PageResult;
import com.zhiwei.agent.knowledge.dto.IngestResultRequest;
import com.zhiwei.agent.api.dto.HotDocumentDto;
import com.zhiwei.agent.api.dto.QualityRow;
import com.zhiwei.agent.knowledge.entity.KbDocument;
import com.zhiwei.agent.knowledge.mapper.KbDocumentMapper;
import com.zhiwei.agent.knowledge.stats.DocStatAccumulator;
import com.zhiwei.agent.knowledge.search.DocumentSearchService;
import com.zhiwei.agent.knowledge.search.SearchIndexReconciler;
import com.zhiwei.agent.knowledge.service.KnowledgeBaseService;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 服务间接口：Python 拉取原文、回传解析结果，运营后台查询与重建索引。
 * <p>
 * 路径前缀 /internal/knowledge，网关拒绝外部访问；服务端由 common-web 的 InternalAuthFilter
 * 校验 X-Internal-Token。调用方：ai-service（content、ingest-result、search）、
 * zhiwei-chat（bases，会话绑定知识库前校验归属）、zhiwei-admin（documents、reindex、stats）。
 */
@Tag(name = "内部-知识服务")
@RestController
@RequestMapping("/internal/knowledge")
public class InternalKnowledgeController {

    private final KnowledgeBaseService knowledgeBaseService;
    private final DocumentQueryService queryService;
    private final DocumentIngestService ingestService;
    private final DocumentIndexService indexService;
    private final DocumentSecurityService securityService;
    private final DocumentSearchService searchService;
    private final SearchIndexReconciler searchIndexReconciler;
    private final DocStatAccumulator statAccumulator;
    private final KbDocumentMapper documentMapper;
    private final KnowledgeAccess access;
    private final AuthorizationService authorizationService;

    public InternalKnowledgeController(KnowledgeBaseService knowledgeBaseService,
                                       DocumentQueryService queryService,
                                       DocumentIngestService ingestService,
                                       DocumentIndexService indexService,
                                       DocumentSecurityService securityService,
                                       DocumentSearchService searchService,
                                       SearchIndexReconciler searchIndexReconciler,
                                       DocStatAccumulator statAccumulator,
                                       KbDocumentMapper documentMapper,
                                       KnowledgeAccess access,
                                       AuthorizationService authorizationService) {
        this.knowledgeBaseService = knowledgeBaseService;
        this.queryService = queryService;
        this.ingestService = ingestService;
        this.indexService = indexService;
        this.securityService = securityService;
        this.searchService = searchService;
        this.searchIndexReconciler = searchIndexReconciler;
        this.statAccumulator = statAccumulator;
        this.documentMapper = documentMapper;
        this.access = access;
        this.authorizationService = authorizationService;
    }

    /** 知识库摘要，含所有者 ID，供对话服务校验"这个知识库是不是当前用户的"。 */
    @Operation(summary = "知识库摘要")
    @GetMapping("/bases/{id}")
    public ApiResult<KnowledgeBaseSummaryDto> base(@PathVariable("id") Long id,
                                                   @RequestParam(value = "userId", required = false) Long userId) {
        // 传了 userId 时校验该用户能否读取（对话绑定共享知识库），不能读返回 403
        return ApiResult.ok(knowledgeBaseService.summary(id, userId));
    }

    /** 运营后台跨用户的文档分页列表，可按知识库、状态、标题过滤。 */
    @Operation(summary = "用户在知识库里看不到的文档 / 可见的机密文档（对话服务问答前调用）")
    @GetMapping("/bases/{id}/restricted-documents")
    public ApiResult<RestrictedDocumentsDto> restricted(@PathVariable("id") Long id, @RequestParam("userId") Long userId) {
        return ApiResult.ok(securityService.restrictedDocuments(access.forUser(userId), id));
    }

    @Operation(summary = "没有绑定知识库的会话的检索范围：用户可读的全部知识库及其中要排除的文档（对话服务问答前调用）")
    @GetMapping("/search-scope")
    public ApiResult<SearchScopeDto> searchScope(@RequestParam("userId") Long userId) {
        return ApiResult.ok(securityService.searchScope(access.forUser(userId)));
    }

    @Operation(summary = "全平台文档分页")
    @GetMapping("/documents")
    public ApiResult<PageResult<DocumentSummaryDto>> page(
            @RequestParam("page") long page,
            @RequestParam("size") long size,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "kbId", required = false) Long kbId) {
        // 运营后台经 Feign 调用时带着操作人身份：按他的数据范围过滤；系统调用（没有用户）不限
        DataScopeFilter scope = UserContext.get() == null
                ? DataScopeFilter.unrestricted() : authorizationService.dataScope();
        return ApiResult.ok(queryService.pageForAdmin(kbId, status, keyword, page, size, scope,
                UserContext.get() == null ? null : authorizationService.current()));
    }

    /**
     * Python 解析前按 documentId 拉取原始文件。加密 PDF 的打开密码（密文）放在响应头 {@code X-File-Password} 里：
     * 首次解析和重新切片都走这个接口，密码不需要塞进 MQ 消息或文档列表。
     */
    @Operation(summary = "读取文档原文")
    @GetMapping("/documents/{id}/content")
    public ResponseEntity<Resource> content(@PathVariable("id") Long id) {
        DocumentIngestService.Original original = ingestService.loadOriginal(id);
        var response = ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename("source", StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.APPLICATION_OCTET_STREAM);
        if (original.filePassword() != null) {
            response.header(FILE_PASSWORD_HEADER, original.filePassword());
        }
        return response.body(original.resource());
    }

    /** 原文接口里携带加密 PDF 打开密码（密文）的响应头。 */
    public static final String FILE_PASSWORD_HEADER = "X-File-Password";

    /** Python 解析过程中逐阶段上报进度，只写 Redis，用于文档列表的进度条。 */
    @Operation(summary = "上报解析进度")
    @PostMapping("/documents/{id}/progress")
    public ApiResult<Void> progress(@PathVariable("id") Long id, @Valid @RequestBody ProgressRequest request) {
        ingestService.recordProgress(id, request.stage(), request.percent(), request.detail());
        return ApiResult.ok();
    }

    /** @param stage 阶段编码；percent 0~100；detail 给人看的说明 */
    public record ProgressRequest(@jakarta.validation.constraints.NotBlank
                                  @jakarta.validation.constraints.Size(max = 20) String stage,
                                  @jakarta.validation.constraints.Min(0) @jakarta.validation.constraints.Max(100) int percent,
                                  @jakarta.validation.constraints.Size(max = 120) String detail) {
    }

    /** Python 开始处理解析任务时上报，文档从 PENDING 变为 PROCESSING；重复上报或状态已变化时静默忽略。 */
    @Operation(summary = "上报开始解析")
    @PostMapping("/documents/{id}/processing")
    public ApiResult<Void> processing(@PathVariable("id") Long id) {
        ingestService.markProcessing(id);
        return ApiResult.ok();
    }

    /** Python 解析完成后回传。载荷包含全文，因此走内部 HTTP 而不是 MQ。 */
    @Operation(summary = "回传解析结果")
    @PostMapping("/documents/{id}/ingest-result")
    public ApiResult<Void> ingestResult(@PathVariable("id") Long id,
                                        @Valid @RequestBody IngestResultRequest request) {
        ingestService.handleResult(id, request);
        return ApiResult.ok();
    }

    /**
     * 重新切片后同步片段数。调用方：ai-service 的重新切片任务（切片规则或参数变了以后，对已就绪的文档重新切分并写回向量库）。
     * 只更新 READY 文档：解析回调对已就绪文档是幂等忽略的，所以重新切片不能复用 ingest-result。
     * 带了全文时一并重写落盘全文与 ES 索引（新的切分策略会清洗 PDF 的页眉页脚，全文检索也要换成干净的全文）。
     */
    @Operation(summary = "重新切片后同步片段数（可带清洗后的全文）")
    @PostMapping("/documents/{id}/chunk-count")
    public ApiResult<Void> chunkCount(@PathVariable("id") Long id, @Valid @RequestBody ChunkCountRequest request) {
        ingestService.updateChunkCount(id, request.chunkCount(), request.fullText());
        return ApiResult.ok();
    }

    /**
     * @param chunkCount 重新切片后的片段数
     * @param fullText   重新抽取并清洗后的全文，可为空（只更新片段数）
     */
    public record ChunkCountRequest(@jakarta.validation.constraints.NotNull
                                    @jakarta.validation.constraints.PositiveOrZero Integer chunkCount,
                                    String fullText) {
    }

    /** 检索库对账请求：最多 1000 个文档 ID。 */
    public record LiveDocumentsRequest(@jakarta.validation.constraints.NotNull
                                       @jakarta.validation.constraints.Size(max = 1000) java.util.List<String> documentIds) {
    }

    /** ai-service 定期对账：返回其中仍在用的文档 ID，其余文档的向量由 ai-service 清理。 */
    @Operation(summary = "检索库对账：仍在用的文档")
    @PostMapping("/documents/live")
    public ApiResult<java.util.List<String>> live(@Valid @RequestBody LiveDocumentsRequest request) {
        return ApiResult.ok(ingestService.liveDocumentIds(request.documentIds()));
    }

    /** 只用已落盘的全文重写该文档的 ES 索引，不重新解析原文；仅 READY 文档可用。 */
    @Operation(summary = "重建单个文档的全文索引")
    @PostMapping("/documents/{id}/reindex")
    public ApiResult<DocumentIndexService.ReindexResult> reindex(@PathVariable("id") Long id) {
        return ApiResult.ok(indexService.reindexOne(id));
    }

    /**
     * 立即执行一轮全文索引对账（平时每小时自动执行）：删掉 ES 里已删除 / 已被取代 / 不存在的文档。
     * ES 或 MySQL 不可用时整轮放弃并返回错误，不会误删；别的实例正在对账时返回 skipped=true。
     */
    @Operation(summary = "全文索引对账")
    @PostMapping("/search-index/reconcile")
    public ApiResult<SearchIndexReconciler.ReconcileResult> reconcileSearchIndex() {
        return ApiResult.ok(searchIndexReconciler.reconcile());
    }

    /** 并行重建全部 READY 文档的 ES 索引，同步等待结束（最长 120 秒）后返回成功 / 失败数量。 */
    @Operation(summary = "重建全部文档的全文索引")
    @PostMapping("/reindex-all")
    public ApiResult<DocumentIndexService.ReindexResult> reindexAll() {
        return ApiResult.ok(indexService.reindexAll());
    }

    /**
     * 文档引用质量榜：被引用次数多、差评也多的文档，运营据此找出需要修订原文的资料。
     *
     * @param limit 返回条数，服务端夹到 1~50
     */
    @Operation(summary = "文档引用质量榜")
    @GetMapping("/quality")
    public ApiResult<List<QualityRow>> quality(@RequestParam(value = "limit", defaultValue = "10") int limit) {
        return ApiResult.ok(indexService.qualityRanking(limit));
    }

    /**
     * 近 days 天被引用最多的文档（读取 Redis 的每日热度 ZSET）。
     *
     * @param days  统计窗口，1~8 天（热度只保留 8 天）
     * @param limit 返回条数
     */
    @Operation(summary = "近 N 天热门文档")
    @GetMapping("/documents/hot")
    public ApiResult<List<HotDocumentDto>> hot(
            @RequestParam(value = "days", defaultValue = "7") int days,
            @RequestParam(value = "limit", defaultValue = "10") int limit) {
        List<HotDocumentDto> rows = statAccumulator.hotDocuments(TenantContext.require(), Math.clamp(days, 1, 8), Math.clamp(limit, 1, 50));
        // Redis 里只有文档 ID，批量补标题；文档已删除时标题为空，前端展示 ID
        if (!rows.isEmpty()) {
            var ids = rows.stream().map(row -> Long.valueOf(row.documentId())).toList();
            var titles = documentMapper.selectBatchIds(ids).stream()
                    .collect(java.util.stream.Collectors.toMap(KbDocument::getId, KbDocument::getTitle, (a, b) -> a));
            rows = rows.stream()
                    .map(row -> new HotDocumentDto(row.documentId(),
                            titles.getOrDefault(Long.valueOf(row.documentId()), ""), row.citations()))
                    .toList();
        }
        return ApiResult.ok(rows);
    }

    /**
     * Agent 工具 list_knowledge_bases：某用户的知识库与可检索文档数。
     * userId 来自对话服务透传的已鉴权用户，Python 不接受模型给出的用户 ID。
     */
    @Operation(summary = "用户知识库概况（Agent 工具）")
    @GetMapping("/users/{userId}/bases")
    public ApiResult<List<com.zhiwei.agent.knowledge.dto.UserBaseRow>> userBases(@PathVariable("userId") Long userId) {
        return ApiResult.ok(knowledgeBaseService.overviewOf(access.forUser(userId)));
    }

    /**
     * Agent 工具 document_status：某用户的文档列表，可按状态 / 标题过滤。
     *
     * @param status  PENDING / PROCESSING / READY / FAILED，可空
     * @param keyword 标题关键词，可空
     * @param limit   1~20
     */
    @Operation(summary = "用户文档状态（Agent 工具）")
    @GetMapping("/users/{userId}/documents")
    public ApiResult<List<DocumentSummaryDto>> userDocuments(
            @PathVariable("userId") Long userId,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "limit", defaultValue = "10") int limit) {
        return ApiResult.ok(queryService.documentsForAgent(userId, status, keyword, limit));
    }

    /** 知识域统计：知识库数、文档数、可检索数、失败数、片段总数，供运营看板。 */
    @Operation(summary = "知识域统计")
    @GetMapping("/stats")
    public ApiResult<KnowledgeStatsDto> stats() {
        return ApiResult.ok(indexService.stats());
    }

    /**
     * 不限所有者的全文检索，供 Python document_lookup 工具调用。
     * 调用方传了 knowledgeBaseId 时只搜该库；该库是否属于当前用户由对话服务在建会话时已校验。
     */
    @Operation(summary = "全文检索（不限所有者）")
    @PostMapping("/search")
    public ApiResult<List<DocumentHitDto>> search(@Valid @RequestBody DocumentSearchRequest request) {
        // ownerId 由 Python 传入当前提问用户：Agent 只能检索该用户可读的知识库（自己的 + 共享给他的）
        int limit = request.limit() <= 0 ? 8 : request.limit();
        if (request.ownerId() == null) {
            return ApiResult.ok(List.of());
        }
        AuthorizationDto who = access.forUser(Long.valueOf(request.ownerId()));
        List<Long> kbIds;
        if (request.knowledgeBaseId() != null && !request.knowledgeBaseId().isBlank()) {
            Long kbId = Long.valueOf(request.knowledgeBaseId());
            knowledgeBaseService.requireReadable(who, kbId);
            kbIds = List.of(kbId);
        } else {
            kbIds = knowledgeBaseService.readableIds(who);
        }
        return ApiResult.ok(searchService.search(request.keyword(), kbIds, limit, who.userId(),
                who.superAdmin() ? 3 : who.maxSecurityLevel()));
    }
}
