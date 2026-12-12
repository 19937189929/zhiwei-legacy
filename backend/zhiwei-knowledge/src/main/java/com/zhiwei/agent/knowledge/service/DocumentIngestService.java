package com.zhiwei.agent.knowledge.service;

import com.zhiwei.agent.common.db.tx.AfterCommit;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.enums.DocumentStatus;
import com.zhiwei.agent.common.enums.NoticeType;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.mq.MqConstants;
import com.zhiwei.agent.common.util.Texts;
import com.zhiwei.agent.knowledge.dto.IngestResultRequest;
import com.zhiwei.agent.knowledge.entity.KbDocument;
import com.zhiwei.agent.knowledge.lifecycle.RevisionTaskService;
import com.zhiwei.agent.knowledge.mapper.KbDocumentMapper;
import com.zhiwei.agent.knowledge.mapper.KnowledgeBaseMapper;
import com.zhiwei.agent.knowledge.mq.KnowledgeEventPublisher;
import com.zhiwei.agent.knowledge.search.DocumentSearchService;
import com.zhiwei.agent.knowledge.storage.StorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 解析链路的 Java 侧：ai-service 拉取原文、上报开始解析、回调结果；死信兜底；新版本就绪后取代旧版本；检索库对账。
 * <p>
 * 状态机（全部是带条件的原子更新，重复回调、乱序到达都不会把状态改错）：
 * <pre>
 *   PENDING --开始解析--> PROCESSING --成功--> READY --新版本就绪--> SUPERSEDED
 *                                  \--失败（未到上限）--> PENDING（30 秒后重试）
 *                                  \--失败（到上限）/ 死信--> FAILED
 * </pre>
 */
@Service
public class DocumentIngestService {

    private static final Logger log = LoggerFactory.getLogger(DocumentIngestService.class);

    private final KbDocumentMapper documentMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final KnowledgeBaseService knowledgeBaseService;
    private final DocumentLookup lookup;
    private final StorageService storageService;
    private final DocumentSearchService searchService;
    private final KnowledgeEventPublisher publisher;
    private final RevisionTaskService revisionTasks;
    private final ParseProgressStore progress;
    /** 落盘与写 ES 的全文最大字符数（agent.knowledge.max-content-chars），超出部分截断。 */
    private final int maxContentChars;

    public DocumentIngestService(KbDocumentMapper documentMapper, KnowledgeBaseMapper knowledgeBaseMapper,
                                 KnowledgeBaseService knowledgeBaseService, DocumentLookup lookup,
                                 StorageService storageService, DocumentSearchService searchService,
                                 KnowledgeEventPublisher publisher, RevisionTaskService revisionTasks,
                                 ParseProgressStore progress,
                                 @Value("${agent.knowledge.max-content-chars:2000000}") int maxContentChars) {
        this.documentMapper = documentMapper;
        this.knowledgeBaseMapper = knowledgeBaseMapper;
        this.knowledgeBaseService = knowledgeBaseService;
        this.lookup = lookup;
        this.storageService = storageService;
        this.searchService = searchService;
        this.publisher = publisher;
        this.revisionTasks = revisionTasks;
        this.progress = progress;
        this.maxContentChars = maxContentChars;
    }

    /** ai-service 拉取原文。 */
    public Original loadOriginal(Long documentId) {
        KbDocument document = lookup.require(documentId);
        return new Original(storageService.load(document.getStoragePath()), document.getFilePassword());
    }

    /**
     * 原文与打开密码。
     *
     * @param filePassword 加密 PDF 的打开密码<b>密文</b>，没有设置时为 null；AI 服务在内存里解密
     */
    public record Original(Resource resource, String filePassword) {
    }

    /** AI 服务上报解析进度（只写 Redis，见 {@link ParseProgressStore}）。 */
    public void recordProgress(Long documentId, String stage, int percent, String detail) {
        progress.record(documentId, stage, percent, detail);
    }

    /** 上报开始解析：只把 PENDING 改成 PROCESSING，重复投递的旧消息或乱序到达的上报不会把状态改错。 */
    public void markProcessing(Long documentId) {
        if (documentMapper.markProcessing(documentId) == 0) {
            log.info("processing report ignored, document not pending: {}", documentId);
        }
    }

    /**
     * 解析回调。已 READY 的文档收到重复回调直接忽略；失败由 Java 控制重试次数。
     *
     * @throws BizException 404 解析期间文档已被删除：ai-service 据此回滚刚写入的向量，
     *                      否则已删除文档的内容会一直留在检索库里、被回答引用
     */
    @Transactional(rollbackFor = Exception.class)
    public void handleResult(Long documentId, IngestResultRequest request) {
        KbDocument document = documentMapper.selectById(documentId);
        if (document == null) {
            log.warn("ingest callback for missing document {}, asking ai-service to roll back its index", documentId);
            throw BizException.notFound("文档已删除");
        }
        if (document.isReady()) {
            log.info("ingest callback ignored, document already ready: {}", documentId);
            return;
        }
        // 有了结果就不再显示进度条：成功显示片段数，失败显示原因（进入自动重试时显示"等待第 n 次重试"）
        AfterCommit.run("clear parse progress " + documentId, () -> progress.clear(documentId));
        if (request.succeeded()) {
            onSuccess(document, request);
        } else {
            onFailure(document, request.errorMessage(), request.shouldRetry());
        }
    }

    /** 死信兜底：直接置为 FAILED，不再自动重试；已可检索 / 已被取代 / 已失败的文档不动，重复死信不会重复通知。 */
    public void markDeadLetter(String documentId) {
        KbDocument document = documentMapper.selectById(Long.valueOf(documentId));
        if (document == null || documentMapper.markDeadLetter(document.getId(),
                "解析任务多次失败，请重试或检查文件内容", MqConstants.MAX_INGEST_ATTEMPTS) == 0) {
            return;
        }
        knowledgeBaseService.evictSummary(document.getKbId());
        publisher.notify(document.getTenantId(), document.getOwnerId(), NoticeType.DOCUMENT,
                "文档解析失败", "《" + document.getTitle() + "》未能完成解析，可在文档列表中重试。");
        log.error("ingest task dead-lettered doc={}", documentId);
    }

    /**
     * 重新切片后更新片段数。只改 READY 文档（已删除、已被取代、解析中的不动），单表条件更新。
     * <p>
     * 带了全文时（切分策略变了，PDF 的全文去掉了页眉页脚），一并重写落盘全文和 ES 索引，
     * 否则关键词检索里还是旧全文。ES 写失败只记日志：全文已经落盘，管理后台"重建索引"即可补上。
     *
     * @param fullText 重新抽取并清洗后的全文；为空表示只更新片段数
     * @throws BizException 文档不存在或不是可检索状态（404）
     */
    public void updateChunkCount(Long documentId, int chunkCount, String fullText) {
        String content = fullText == null ? "" : fullText.strip();
        if (content.length() > maxContentChars) {
            content = content.substring(0, maxContentChars);
        }
        var update = Wrappers.<KbDocument>lambdaUpdate()
                .set(KbDocument::getChunkCount, chunkCount)
                .set(!content.isEmpty(), KbDocument::getCharCount, content.length())
                .eq(KbDocument::getId, documentId)
                .eq(KbDocument::getStatus, DocumentStatus.READY.name());
        if (documentMapper.update(null, update) == 0) {
            throw BizException.notFound("文档不存在或不是可检索状态");
        }
        if (content.isEmpty()) {
            return;
        }
        storageService.writeExtracted(documentId, content);
        try {
            searchService.index(documentMapper.selectById(documentId), content);
        } catch (Exception e) {
            log.error("reindex after rechunk failed doc={}", documentId, e);
        }
    }

    /**
     * 检索库对账：给定 ID 中仍在用（未删除、未被取代）的文档。删除与取代是终态，其余文档的向量由 ai-service 清理；
     * 解析失败不算终态（用户可以重试），不在这里判为失效。跨租户查询，只供内部调用。
     */
    public List<String> liveDocumentIds(List<String> documentIds) {
        List<Long> ids = documentIds.stream().filter(s -> s != null && s.matches("\\d{1,19}"))
                .map(Long::valueOf).distinct().toList();
        if (ids.isEmpty()) {
            return List.of();
        }
        return TenantContext.ignore(() -> documentMapper.selectLiveIds(ids)).stream().map(String::valueOf).toList();
    }

    /**
     * 解析成功：全文写入对象存储 → 标记 READY → 写 ES → 通知 → 取代旧版本。
     * 先落全文再写 ES：ES 写失败后可以用存储里的全文重建，不必再让 ai-service 解析一遍。
     */
    private void onSuccess(KbDocument document, IngestResultRequest request) {
        String content = request.fullText() == null ? "" : request.fullText().strip();
        if (content.isEmpty()) {
            // 报成功却没抽出文字（典型是扫描版 PDF），按失败处理走重试计数
            onFailure(document, "解析结果为空，可能是扫描件或加密文档", false);
            return;
        }
        if (content.length() > maxContentChars) {
            content = content.substring(0, maxContentChars);
        }
        storageService.writeExtracted(document.getId(), content);

        int chunkCount = request.chunkCount() == null ? 0 : request.chunkCount();
        // 条件更新：只改解析相关的列（不覆盖解析期间被调整的密级、有效期），并发的重复回调只有一个成功
        if (documentMapper.markReady(document.getId(), chunkCount, content.length()) == 0) {
            log.info("ingest success ignored, document already ready or superseded: {}", document.getId());
            return;
        }
        knowledgeBaseService.evictSummary(document.getKbId());
        // 重新读取当前行：ES 里要写的是现在的密级与有效期，而不是回调开始时读到的旧值
        KbDocument current = documentMapper.selectById(document.getId());
        try {
            searchService.index(current, content);
        } catch (Exception e) {
            log.error("index document failed doc={}", document.getId(), e);
            documentMapper.markIndexFailed(document.getId(), "全文索引写入失败，请重试");
            return;
        }
        publisher.notify(current.getTenantId(), current.getOwnerId(), NoticeType.DOCUMENT, "文档解析完成",
                "《" + current.getTitle() + "》已切分为 " + current.getChunkCount() + " 个片段，可以开始提问了。");
        supersedePreviousVersions(current);
    }

    /** 解析失败：按失败次数 CAS 记一次失败；未到上限进入 30 秒延迟重试，到上限落 FAILED 并通知。 */
    /**
     * @param retryable false 表示文件本身的问题（没有文字、需要密码……），重试多少次结果都一样：直接置为失败，
     *                  不再按 30 秒间隔空跑剩下的几轮，用户马上就能看到原因并处理
     */
    private void onFailure(KbDocument document, String reason, boolean retryable) {
        int expected = document.getAttempts() == null ? 0 : document.getAttempts();
        int attempt = expected + 1;
        String error = Texts.truncate(reason, 400);
        // 不可重试时把上限设成本次的次数，SQL 里 attempts + 1 >= 上限即落 FAILED
        int maxAttempts = retryable ? MqConstants.MAX_INGEST_ATTEMPTS : attempt;
        if (documentMapper.recordIngestFailure(document.getId(), expected, error, maxAttempts) == 0) {
            log.info("ingest failure ignored, document state changed: {}", document.getId());
            return;
        }
        document.setAttempts(attempt);
        document.setErrorMessage(error);
        if (attempt < maxAttempts) {
            publisher.scheduleRetry(document, attempt);
            return;
        }
        knowledgeBaseService.evictSummary(document.getKbId());
        publisher.notify(document.getTenantId(), document.getOwnerId(), NoticeType.DOCUMENT, "文档解析失败",
                "《" + document.getTitle() + "》解析失败：" + error);
    }

    /**
     * 新版本可检索之后，让同一版本组里更早的版本退出检索：置为 SUPERSEDED、记录被谁取代，
     * 写删除事件（ai-service 清理向量、本服务清理 ES 索引），知识库文档数 -1，旧版本名下未完成的修订任务自动完成。
     * 记录与原文保留：历史回答里的引用仍能打开当时的版本。
     * <p>
     * 在解析完成之后才切换，而不是上传时：新版本解析失败的话旧版本还在，知识库不会出现空窗。
     */
    void supersedePreviousVersions(KbDocument current) {
        if (current.getVersionNo() == null || current.getVersionNo() <= 1) {
            return;
        }
        List<KbDocument> older = documentMapper.selectList(Wrappers.<KbDocument>lambdaQuery()
                .eq(KbDocument::getVersionGroupId, current.versionGroup())
                .lt(KbDocument::getVersionNo, current.getVersionNo())
                .ne(KbDocument::getStatus, DocumentStatus.SUPERSEDED.name()));
        for (KbDocument old : older) {
            int changed = documentMapper.update(null, Wrappers.<KbDocument>lambdaUpdate()
                    .set(KbDocument::getStatus, DocumentStatus.SUPERSEDED.name())
                    .set(KbDocument::getSupersededBy, current.getId())
                    .eq(KbDocument::getId, old.getId())
                    .ne(KbDocument::getStatus, DocumentStatus.SUPERSEDED.name()));
            if (changed == 0) {
                continue;
            }
            knowledgeBaseMapper.changeDocumentCount(old.getKbId(), -1);
            // 删除事件与取代在同一个事务里提交：ai-service 删向量、IndexCleanupConsumer 删 ES 索引（失败重试）。
            // 提交后再尽力删一次索引，让旧版本尽快退出全文搜索；原来在事务里直接删，事务回滚时旧版本还在用、索引却没了
            publisher.documentDeleted(old);
            Long oldId = old.getId();
            AfterCommit.run("delete index of superseded document " + oldId, () -> searchService.deleteQuietly(oldId));
            int done = revisionTasks.completeForDocument(old, "已上传新版本 v" + current.getVersionNo());
            log.info("document {} superseded by {} (v{}), {} tasks completed", old.getId(), current.getId(),
                    current.getVersionNo(), done);
        }
        knowledgeBaseService.evictSummary(current.getKbId());
    }
}
