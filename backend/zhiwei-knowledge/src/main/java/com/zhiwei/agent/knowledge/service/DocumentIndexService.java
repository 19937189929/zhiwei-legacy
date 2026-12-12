package com.zhiwei.agent.knowledge.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.api.dto.KnowledgeStatsDto;
import com.zhiwei.agent.api.dto.QualityRow;
import com.zhiwei.agent.common.concurrent.ThreadPools;
import com.zhiwei.agent.common.enums.DocumentStatus;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.knowledge.entity.KbDocument;
import com.zhiwei.agent.knowledge.entity.KnowledgeBase;
import com.zhiwei.agent.knowledge.mapper.KbDocumentMapper;
import com.zhiwei.agent.knowledge.mapper.KnowledgeBaseMapper;
import com.zhiwei.agent.knowledge.search.DocumentSearchService;
import com.zhiwei.agent.knowledge.storage.StorageService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 运维视角的文档能力：重建全文索引、看板统计、引用质量榜。
 */
@Service
public class DocumentIndexService {

    private static final Logger log = LoggerFactory.getLogger(DocumentIndexService.class);
    /** 全量重建最多等待的时间；超时未完成的既不计成功也不计失败，后台继续执行完。 */
    private static final long REINDEX_ALL_TIMEOUT_SECONDS = 120;

    private final KbDocumentMapper documentMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final DocumentLookup lookup;
    private final DocumentSearchService searchService;
    private final StorageService storageService;

    /** 固定线程池 + 信号量双重限制，避免一次性打满 ES 和对象存储 IO。 */
    private final ThreadPoolExecutor reindexPool = ThreadPools.fixed("knowledge-reindex", 4, 200);
    private final Semaphore reindexPermits = new Semaphore(4);

    public DocumentIndexService(KbDocumentMapper documentMapper, KnowledgeBaseMapper knowledgeBaseMapper,
                                DocumentLookup lookup, DocumentSearchService searchService,
                                StorageService storageService) {
        this.documentMapper = documentMapper;
        this.knowledgeBaseMapper = knowledgeBaseMapper;
        this.lookup = lookup;
        this.searchService = searchService;
        this.storageService = storageService;
    }

    /** 用落盘的全文重写单篇文档的 ES 索引，不重新解析原文；仅 READY 文档可用。 */
    public ReindexResult reindexOne(Long documentId) {
        KbDocument document = lookup.require(documentId);
        if (!document.isReady()) {
            throw BizException.badRequest("仅已完成的文档可以重建索引");
        }
        searchService.index(document, storageService.readExtracted(documentId));
        return new ReindexResult(1, 1, 0, 0);
    }

    /** 并行重建所有 READY 文档的 ES 索引。请求链路带着租户，所以只会重建本企业的文档。 */
    public ReindexResult reindexAll() {
        long start = System.currentTimeMillis();
        List<KbDocument> documents = documentMapper.selectList(Wrappers.<KbDocument>lambdaQuery()
                .eq(KbDocument::getStatus, DocumentStatus.READY.name()));
        AtomicInteger success = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        List<CompletableFuture<Void>> futures = documents.stream()
                .map(doc -> CompletableFuture.runAsync(() -> reindexWithPermit(doc, success, failed), reindexPool))
                .toList();
        try {
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new))
                    .get(REINDEX_ALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            log.error("reindex all timed out after {}s, remaining tasks keep running", REINDEX_ALL_TIMEOUT_SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            log.error("reindex all failed", e);
        }
        return new ReindexResult(documents.size(), success.get(), failed.get(), System.currentTimeMillis() - start);
    }

    private void reindexWithPermit(KbDocument doc, AtomicInteger success, AtomicInteger failed) {
        try {
            reindexPermits.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failed.incrementAndGet();
            return;
        }
        try {
            searchService.index(doc, storageService.readExtracted(doc.getId()));
            success.incrementAndGet();
        } catch (Exception e) {
            failed.incrementAndGet();
            log.warn("reindex failed doc={}", doc.getId(), e);
        } finally {
            reindexPermits.release();
        }
    }

    /** 运营看板：知识库数、文档数（均不含已删除）、可检索数、失败数、片段总数。 */
    public KnowledgeStatsDto stats() {
        long bases = knowledgeBaseMapper.selectCount(null);
        long documents = documentMapper.selectCount(null);
        long ready = countByStatus(DocumentStatus.READY);
        long failed = countByStatus(DocumentStatus.FAILED);
        return new KnowledgeStatsDto(bases, documents, ready, failed, documentMapper.sumChunks());
    }

    /** 引用质量榜：运营后台展示"被引用多、差评也多"、最需要修订的文档。 */
    public List<QualityRow> qualityRanking(int limit) {
        List<KbDocument> documents = documentMapper.qualityRanking(Math.clamp(limit, 1, 50));
        Map<Long, KnowledgeBase> bases = lookup.basesOf(documents);
        return documents.stream()
                .map(doc -> new QualityRow(
                        String.valueOf(doc.getId()),
                        String.valueOf(doc.getKbId()),
                        bases.containsKey(doc.getKbId()) ? bases.get(doc.getKbId()).getName() : "",
                        doc.getTitle(),
                        doc.getCiteCount() == null ? 0 : doc.getCiteCount(),
                        doc.getNegCount() == null ? 0 : doc.getNegCount(),
                        negativeRate(doc.getNegCount(), doc.getCiteCount()),
                        doc.getLastCitedAt()))
                .toList();
    }

    private long countByStatus(DocumentStatus status) {
        return documentMapper.selectCount(Wrappers.<KbDocument>lambdaQuery().eq(KbDocument::getStatus, status.name()));
    }

    /** 差评率，保留两位小数的百分比；没有被引用时为 0。 */
    static double negativeRate(Integer neg, Integer cite) {
        if (cite == null || cite == 0) {
            return 0;
        }
        return Math.round((neg == null ? 0 : neg) * 10000.0 / cite) / 100.0;
    }

    /** 应用关闭时停止接收新的重建任务，已提交的任务继续执行完。 */
    @PreDestroy
    public void shutdown() {
        reindexPool.shutdown();
    }

    /**
     * 重建索引结果。
     *
     * @param total     参与重建的文档数（READY 状态）
     * @param succeeded 成功写入 ES 的数量
     * @param failed    失败数量；超时未完成的既不计成功也不计失败
     * @param elapsedMs 耗时，单位毫秒
     */
    public record ReindexResult(int total, int succeeded, int failed, long elapsedMs) {
    }
}
