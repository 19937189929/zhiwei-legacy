package com.zhiwei.agent.knowledge.service;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.common.crypto.SecretCipher;
import com.zhiwei.agent.api.dto.DocumentSummaryDto;
import com.zhiwei.agent.common.db.tx.AfterCommit;
import com.zhiwei.agent.common.enums.DocumentStatus;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.common.util.Texts;
import com.zhiwei.agent.knowledge.domain.SecurityLevel;
import com.zhiwei.agent.knowledge.dto.UploadResponse;
import com.zhiwei.agent.knowledge.entity.KbDocument;
import com.zhiwei.agent.knowledge.entity.KnowledgeBase;
import com.zhiwei.agent.knowledge.lifecycle.RevisionTaskService;
import com.zhiwei.agent.knowledge.mapper.KbDocumentMapper;
import com.zhiwei.agent.knowledge.mapper.KnowledgeBaseMapper;
import com.zhiwei.agent.knowledge.mq.KnowledgeEventPublisher;
import com.zhiwei.agent.knowledge.search.DocumentSearchService;
import com.zhiwei.agent.knowledge.stats.KnowledgeBloomFilters;
import com.zhiwei.agent.knowledge.storage.StorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 用户对文档的写操作：上传（含上传新版本）、删除、重试解析、设置有效期，以及删除知识库时清理历史版本。
 * <p>
 * 相关职责拆在同包的其他服务里：查询与下载 {@link DocumentQueryService}、解析回调与版本取代
 * {@link DocumentIngestService}、密级 {@link DocumentSecurityService}、索引运维 {@link DocumentIndexService}；
 * 取文档与权限校验 {@link DocumentLookup}、存储额度 {@link StorageQuotaGateway} 是它们共用的组件。
 */
@Service
public class DocumentService {

    private static final Logger log = LoggerFactory.getLogger(DocumentService.class);
    /** 排队中 / 解析中超过这个时长仍没有结果，视为解析进程已经异常退出，允许手动重试。 */
    static final Duration STALE_PROCESSING = Duration.ofMinutes(10);

    private final KbDocumentMapper documentMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final KnowledgeBaseService knowledgeBaseService;
    private final DocumentLookup lookup;
    private final StorageService storageService;
    private final StorageQuotaGateway storageQuota;
    private final DocumentSearchService searchService;
    private final KnowledgeEventPublisher publisher;
    private final KnowledgeBloomFilters bloom;
    private final RevisionTaskService revisionTasks;
    private final SecretCipher cipher;
    private final TransactionTemplate transactionTemplate;

    public DocumentService(KbDocumentMapper documentMapper, KnowledgeBaseMapper knowledgeBaseMapper,
                           KnowledgeBaseService knowledgeBaseService, DocumentLookup lookup,
                           StorageService storageService, StorageQuotaGateway storageQuota,
                           DocumentSearchService searchService, KnowledgeEventPublisher publisher,
                           KnowledgeBloomFilters bloom, RevisionTaskService revisionTasks,
                           SecretCipher cipher, PlatformTransactionManager transactionManager) {
        this.documentMapper = documentMapper;
        this.knowledgeBaseMapper = knowledgeBaseMapper;
        this.knowledgeBaseService = knowledgeBaseService;
        this.lookup = lookup;
        this.storageService = storageService;
        this.storageQuota = storageQuota;
        this.searchService = searchService;
        this.publisher = publisher;
        this.bloom = bloom;
        this.revisionTasks = revisionTasks;
        this.cipher = cipher;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * 上传文档（可作为某个文档的新版本）。
     * <ol>
     *   <li>校验密级、新版本的前提、知识库写权限，按文件大小预检存储额度（快失败）；</li>
     *   <li>上传对象存储，拿到真实大小与 SHA-256；</li>
     *   <li>去重：同库已有相同内容且不是失败状态的文档时，删掉刚上传的对象、直接返回已有文档；</li>
     *   <li>原子预占存储额度，失败时删除对象，不留下无主文件；</li>
     *   <li>一个事务里：锁知识库行 → 插入文档 → 文档数 +1 → 解析任务写进事务消息表。失败时删对象、退额度。</li>
     * </ol>
     *
     * @param replaceDocumentId 非空时作为该文档的新版本：继承版本组、版本号 +1；新版本解析完成前旧版本照常回答
     * @param expireAt          有效期，可为空
     */
    public UploadResponse upload(AuthorizationDto who, Long kbId, MultipartFile file, Integer securityLevel,
                                 Long replaceDocumentId, LocalDateTime expireAt) {
        SecurityLevel level = SecurityLevel.of(securityLevel);
        level.requireAssignableBy(who);
        KbDocument previous = replaceDocumentId == null ? null : requireReplaceable(who, replaceDocumentId, kbId);
        // 往共享知识库上传同样需要写权限；存储额度记在上传者自己名下
        KnowledgeBase base = knowledgeBaseService.requireWritable(who, kbId);
        Long userId = who.userId();
        storageQuota.precheck(userId, file == null ? 0 : file.getSize());

        StorageService.StoredFile stored = storageService.store(file);
        KbDocument duplicate = findDuplicate(kbId, stored.sha256());
        if (duplicate != null) {
            storageService.delete(stored.objectKey());
            log.info("duplicate upload detected kb={} hash={} existing={}",
                    kbId, stored.sha256().substring(0, 12), duplicate.getId());
            return UploadResponse.duplicateOf(duplicate);
        }
        if (!storageQuota.reserve(userId, stored.size())) {
            storageService.delete(stored.objectKey());
            throw new BizException(ErrorCode.STORAGE_EXCEEDED, "存储空间不足，请删除部分文档或联系管理员扩容");
        }

        KbDocument document = newDocument(base, userId, file.getOriginalFilename(), stored, level, expireAt, previous);
        // 先写布隆过滤器再落库：落库成功后立即按 ID 访问时，过滤器里一定已经有它
        bloom.addDocument(document.getId());
        try {
            transactionTemplate.executeWithoutResult(status -> {
                // 先锁知识库行（与删除知识库的加锁顺序一致）：两者串行，知识库不会在上传进行中被删掉、留下孤儿文档
                if (knowledgeBaseMapper.lockForUpdate(kbId) == null) {
                    throw BizException.notFound("知识库已被删除");
                }
                documentMapper.insert(document);
                knowledgeBaseMapper.changeDocumentCount(kbId, 1);
                // 解析任务随事务提交写进事务消息表，MQ 暂时不可用时由中继重试，文档不会卡在"待解析"
                publisher.dispatchIngest(document, 0);
            });
        } catch (RuntimeException e) {
            storageService.delete(stored.objectKey());
            storageQuota.releaseQuietly(userId, stored.size());
            if (e instanceof DuplicateKeyException && previous != null) {
                // (version_group_id, version_no) 唯一：两个人同时上传新版本，后提交的回滚
                throw BizException.badRequest("该文档的另一个新版本刚刚上传，请刷新后基于最新版本重新上传");
            }
            throw e;
        }
        knowledgeBaseService.evictSummary(kbId);
        return UploadResponse.created(document);
    }

    /**
     * 删除文档：软删除（权限与可见性立即生效）→ 文档数 -1 → 写删除事件（事务消息：ai-service 删向量、
     * 本服务的 IndexCleanupConsumer 删 ES 索引，失败都会重试）→ 关闭修订任务；
     * 原文、解析全文、存储额度在事务提交后清理，ES 索引也在提交后先尽力删一次——它们不会随数据库回滚。
     */
    @Transactional(rollbackFor = Exception.class)
    public void delete(AuthorizationDto who, Long documentId) {
        KbDocument document = lookup.requireWritable(who, documentId);
        // 影响 0 行：并发的另一个删除请求已经删掉了它，计数与外部资源都由那个请求处理
        if (documentMapper.deleteById(documentId) == 0) {
            return;
        }
        // 被取代时已经从文档数里扣过一次，这里再扣会让计数漂移
        if (!document.isSuperseded()) {
            knowledgeBaseMapper.changeDocumentCount(document.getKbId(), -1);
        }
        knowledgeBaseService.evictSummary(document.getKbId());
        publisher.documentDeleted(document);
        revisionTasks.closeForDocument(documentId, "文档已删除");
        AfterCommit.run("cleanup deleted document " + documentId, () -> {
            storageService.delete(document.getStoragePath());
            storageService.deleteExtracted(documentId);
            // 快速路径：尽量让搜索结果马上不再出现它。失败不要紧，上面的删除事件会由 IndexCleanupConsumer 重试
            searchService.deleteQuietly(documentId);
            storageQuota.releaseQuietly(document.getOwnerId(), document.fileSizeOrZero());
        });
    }

    /**
     * 删除知识库：由知识库服务做权限与"库里没有在用文档"的校验（加锁），再清理留存的历史版本。
     * 历史版本在被取代时已经删过 ES 索引和向量，这里只剩原文、解析全文与存储额度，提交后清理。
     * 放在文档服务里编排，是因为文档服务依赖知识库服务，反过来注入会形成循环依赖。
     */
    @Transactional(rollbackFor = Exception.class)
    public void deleteKnowledgeBase(AuthorizationDto who, Long kbId) {
        knowledgeBaseService.delete(who, kbId);
        List<KbDocument> history = documentMapper.selectList(Wrappers.<KbDocument>lambdaQuery()
                .eq(KbDocument::getKbId, kbId)
                .eq(KbDocument::getStatus, DocumentStatus.SUPERSEDED.name()));
        history.forEach(old -> documentMapper.deleteById(old.getId()));
        AfterCommit.run("purge superseded versions of kb " + kbId, () -> history.forEach(old -> {
            storageService.delete(old.getStoragePath());
            storageService.deleteExtracted(old.getId());
            storageQuota.releaseQuietly(old.getOwnerId(), old.fileSizeOrZero());
        }));
        if (!history.isEmpty()) {
            log.info("knowledge base {} deleted with {} superseded versions purged", kbId, history.size());
        }
    }

    /**
     * 手动重试解析：只允许解析失败的文档，以及排队 / 解析超过 {@link #STALE_PROCESSING} 仍没有结果的文档。
     * 状态重置与解析任务消息在同一个事务里，不会出现"已改回待解析、却没有任务"的卡死状态。
     *
     * @param password 加密 PDF 的打开密码，可为空（沿用之前填过的）；只存密文，AI 服务下载原文时一并取走
     */
    public void retry(AuthorizationDto who, Long documentId, String password) {
        KbDocument document = lookup.requireWritable(who, documentId);
        String secret = password == null || password.isEmpty() ? null : password;
        if (secret != null && !"pdf".equalsIgnoreCase(document.getFileType())) {
            throw BizException.badRequest("只有 PDF 文档可以设置打开密码");
        }
        LocalDateTime now = LocalDateTime.now();
        if (!document.isRetryableAt(now, STALE_PROCESSING)) {
            throw BizException.badRequest(switch (document.statusEnum()) {
                case PENDING, PROCESSING -> "文档正在解析中，请稍候";
                case SUPERSEDED -> "这是已被取代的历史版本，不能重新解析";
                default -> "文档已经解析完成，无需重试";
            });
        }
        transactionTemplate.executeWithoutResult(status -> {
            if (documentMapper.resetForRetry(documentId, document.getStatus(), now.minus(STALE_PROCESSING)) == 0) {
                throw BizException.badRequest("文档状态已变化，请刷新后重试");
            }
            if (secret != null) {
                documentMapper.update(null, Wrappers.<KbDocument>lambdaUpdate()
                        .set(KbDocument::getFilePassword, cipher.encrypt(secret))
                        .eq(KbDocument::getId, documentId));
            }
            document.setAttempts(0);
            publisher.dispatchIngest(document, 0);
        });
    }

    /** 设置 / 清除有效期（要求可写；历史版本只读）。延长有效期后，已过期产生的修订任务由负责人自行完成。 */
    public DocumentSummaryDto setExpiry(AuthorizationDto who, Long documentId, LocalDateTime expireAt) {
        KbDocument document = lookup.requireEditable(who, documentId);
        documentMapper.update(null, Wrappers.<KbDocument>lambdaUpdate()
                .set(KbDocument::getExpireAt, expireAt)
                .eq(KbDocument::getId, documentId));
        document.setExpireAt(expireAt);
        return lookup.toSummary(document);
    }

    // ------------------------------------------------------------------ 内部

    /** 新版本的前提：对旧版本可写、在同一个知识库、旧版本不是已被取代的历史版本。 */
    private KbDocument requireReplaceable(AuthorizationDto who, Long replaceDocumentId, Long kbId) {
        KbDocument previous = lookup.requireWritable(who, replaceDocumentId);
        if (!previous.getKbId().equals(kbId)) {
            throw BizException.badRequest("新版本必须上传到原文档所在的知识库");
        }
        if (previous.isSuperseded()) {
            throw BizException.badRequest("该版本已被取代，请基于最新版本上传");
        }
        return previous;
    }

    /** 同一知识库内内容相同、且不是失败状态的文档（解析中的也算，连点两次上传只解析一次）。 */
    private KbDocument findDuplicate(Long kbId, String sha256) {
        return documentMapper.selectOne(Wrappers.<KbDocument>lambdaQuery()
                .eq(KbDocument::getKbId, kbId)
                .eq(KbDocument::getContentHash, sha256)
                .ne(KbDocument::getStatus, DocumentStatus.FAILED.name())
                .orderByDesc(KbDocument::getCreatedAt)
                .last("LIMIT 1"));
    }

    private KbDocument newDocument(KnowledgeBase base, Long ownerId, String fileName, StorageService.StoredFile stored,
                                   SecurityLevel level, LocalDateTime expireAt, KbDocument previous) {
        KbDocument document = new KbDocument();
        document.setId(IdWorker.getId());
        document.setKbId(base.getId());
        document.setTenantId(base.getTenantId());
        document.setOwnerId(ownerId);
        document.setTitle(titleOf(fileName));
        document.setFileName(fileName);
        document.setFileType(stored.extension());
        document.setFileSize(stored.size());
        document.setStoragePath(stored.objectKey());
        document.setBucket(stored.bucket());
        document.setContentHash(stored.sha256());
        document.setStatus(DocumentStatus.PENDING.name());
        document.setSecurityLevel(level.code());
        document.setChunkCount(0);
        document.setCharCount(0);
        document.setAttempts(0);
        document.setCiteCount(0);
        document.setNegCount(0);
        document.setExpireAt(expireAt);
        if (previous == null) {
            document.setVersionGroupId(document.getId());
            document.setVersionNo(1);
        } else {
            // 版本号取版本组内所有记录（含已删除）的最大值 + 1，只增不减
            document.setVersionGroupId(previous.versionGroup());
            document.setVersionNo(documentMapper.selectMaxVersionNo(previous.versionGroup()) + 1);
        }
        return document;
    }

    /** 由原始文件名生成标题：去掉目录部分和扩展名，最长 120 字。 */
    static String titleOf(String filename) {
        if (filename == null) {
            return "未命名文档";
        }
        String name = filename.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            name = name.substring(0, dot);
        }
        return Texts.truncate(name, 120);
    }
}
