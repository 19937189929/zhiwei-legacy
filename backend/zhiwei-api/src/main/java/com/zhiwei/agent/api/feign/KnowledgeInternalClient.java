package com.zhiwei.agent.api.feign;

import com.zhiwei.agent.api.dto.RestrictedDocumentsDto;
import com.zhiwei.agent.api.dto.SearchScopeDto;
import com.zhiwei.agent.api.dto.DocumentHitDto;
import com.zhiwei.agent.api.dto.DocumentSearchRequest;
import com.zhiwei.agent.api.dto.DocumentSummaryDto;
import com.zhiwei.agent.api.dto.HotDocumentDto;
import com.zhiwei.agent.api.dto.KnowledgeBaseSummaryDto;
import com.zhiwei.agent.api.dto.QualityRow;
import com.zhiwei.agent.api.dto.KnowledgeStatsDto;
import com.zhiwei.agent.api.dto.ReindexResultDto;
import com.zhiwei.agent.common.api.ApiResult;
import com.zhiwei.agent.common.api.PageResult;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;

/**
 * 知识服务的内部契约。
 */
@FeignClient(name = "zhiwei-knowledge", path = "/internal/knowledge", configuration = InternalFeignConfig.class,
        fallbackFactory = DegradeFallbackFactory.KnowledgeFallback.class)
public interface KnowledgeInternalClient {

    /** 知识库摘要，用于校验归属；不存在时返回错误结果，由 Results.call 转成异常。 */
    @GetMapping("/bases/{id}")
    ApiResult<KnowledgeBaseSummaryDto> getBase(@PathVariable("id") Long id,
                                               @RequestParam(value = "userId", required = false) Long userId);

    /** 全平台文档分页（运营视角）。 */
    /** 用户在知识库里看不到的文档、可见但机密的文档（问答检索排除 / 引用审计用）。 */
    @GetMapping("/bases/{id}/restricted-documents")
    ApiResult<RestrictedDocumentsDto> restrictedDocuments(@PathVariable("id") Long id, @RequestParam("userId") Long userId);

    /** 没有绑定知识库的会话：用户可读的全部知识库，以及其中要排除的文档、可见的机密文档。 */
    @GetMapping("/search-scope")
    ApiResult<SearchScopeDto> searchScope(@RequestParam("userId") Long userId);

    @GetMapping("/documents")
    ApiResult<PageResult<DocumentSummaryDto>> pageDocuments(@RequestParam("page") long page,
                                                            @RequestParam("size") long size,
                                                            @RequestParam(value = "status", required = false) String status,
                                                            @RequestParam(value = "keyword", required = false) String keyword,
                                                            @RequestParam(value = "kbId", required = false) Long kbId);

    /** 用落盘全文重建单个 READY 文档的 ES 索引。 */
    @PostMapping("/documents/{id}/reindex")
    ApiResult<ReindexResultDto> reindex(@PathVariable("id") Long id);

    /** 重建全部 READY 文档的 ES 索引。文档多时耗时可能超过 Feign 的 10 秒读超时。 */
    @PostMapping("/reindex-all")
    ApiResult<ReindexResultDto> reindexAll();

    /** 知识域统计。 */
    @GetMapping("/stats")
    ApiResult<KnowledgeStatsDto> stats();

    /** ES 全文检索。 */
    @PostMapping("/search")
    ApiResult<List<DocumentHitDto>> search(@RequestBody DocumentSearchRequest request);

    /** 文档引用质量榜：被引用多、差评也多的文档，运营据此安排原文修订。 */
    @GetMapping("/quality")
    ApiResult<List<QualityRow>> quality(@RequestParam("limit") int limit);

    /** 近 days 天被引用最多的文档（Redis 中的每日热度榜）。 */
    @GetMapping("/documents/hot")
    ApiResult<List<HotDocumentDto>> hotDocuments(@RequestParam("days") int days,
                                                  @RequestParam("limit") int limit);
}
