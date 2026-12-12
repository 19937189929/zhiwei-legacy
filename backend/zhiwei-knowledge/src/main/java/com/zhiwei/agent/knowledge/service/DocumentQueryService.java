package com.zhiwei.agent.knowledge.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.api.dto.DocumentSummaryDto;
import com.zhiwei.agent.common.api.PageResult;
import com.zhiwei.agent.common.enums.DocumentStatus;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.security.DataScopeFilter;
import com.zhiwei.agent.knowledge.access.KnowledgeAccess;
import com.zhiwei.agent.knowledge.entity.KbDocument;
import com.zhiwei.agent.knowledge.mapper.KbDocumentMapper;
import com.zhiwei.agent.knowledge.storage.StorageService;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Locale;

/**
 * 文档查询：列表、版本历史、下载、预签名地址、Agent 工具用的"我的文档"。只读，不改状态。
 */
@Service
public class DocumentQueryService {

    private final KbDocumentMapper documentMapper;
    private final KnowledgeBaseService knowledgeBaseService;
    private final DocumentLookup lookup;
    private final StorageService storageService;
    private final DocumentSecurityService security;

    public DocumentQueryService(KbDocumentMapper documentMapper, KnowledgeBaseService knowledgeBaseService,
                                DocumentLookup lookup, StorageService storageService,
                                DocumentSecurityService security) {
        this.documentMapper = documentMapper;
        this.knowledgeBaseService = knowledgeBaseService;
        this.lookup = lookup;
        this.storageService = storageService;
        this.security = security;
    }

    /**
     * 用户端文档分页：指定知识库时先校验可读，再按知识库查（共享库里别人上传的也能看到，
     * 但密级高于自己可见密级的不显示）；不指定时查自己上传的全部文档。
     */
    public PageResult<DocumentSummaryDto> pageForUser(AuthorizationDto who, Long kbId, String status,
                                                      String keyword, long page, long size) {
        if (kbId != null) {
            knowledgeBaseService.requireReadable(who, kbId);
        }
        return page(kbId == null ? who.userId() : null, kbId, null, status, keyword, page, size, null,
                who.userId(), DocumentSecurityService.readableLevelCap(who));
    }

    /**
     * 可读的全部知识库里的文档（工作台"最近文档"）：范围与知识库列表一致（自己的 + 按可见性共享的），
     * 密级高于自己可见密级的不显示，按上传时间倒序。
     */
    public PageResult<DocumentSummaryDto> pageReadable(AuthorizationDto who, String status, String keyword,
                                                       long page, long size) {
        List<Long> kbIds = knowledgeBaseService.readableIds(who);
        if (kbIds.isEmpty()) {
            return PageResult.of(List.of(), 0, page, size);
        }
        return page(null, null, kbIds, status, keyword, page, size, null,
                who.userId(), DocumentSecurityService.readableLevelCap(who));
    }

    /**
     * 运营后台文档分页：不限上传者，但受操作人的数据范围约束。
     *
     * @param who 操作人；系统调用（没有用户上下文）时为 null，不限密级
     */
    public PageResult<DocumentSummaryDto> pageForAdmin(Long kbId, String status, String keyword, long page, long size,
                                                       DataScopeFilter scope, AuthorizationDto who) {
        return page(null, kbId, null, status, keyword, page, size, scope,
                who == null ? null : who.userId(), who == null ? null : DocumentSecurityService.readableLevelCap(who));
    }

    /** Agent 工具 document_status：当前用户的文档，可按状态 / 标题过滤，最多 limit 条。 */
    public List<DocumentSummaryDto> documentsForAgent(Long userId, String status, String keyword, int limit) {
        return page(userId, null, null, status, keyword, 1, Math.clamp(limit, 1, 20), null, null, null).records();
    }

    /** 版本历史（新 → 旧）：要求对文档可读，只列出读者能看到密级的版本。 */
    public List<DocumentSummaryDto> versions(AuthorizationDto who, Long documentId) {
        KbDocument document = lookup.requireReadable(who, documentId);
        List<KbDocument> versions = documentMapper.selectList(Wrappers.<KbDocument>lambdaQuery()
                        .eq(KbDocument::getVersionGroupId, document.versionGroup())
                        .orderByDesc(KbDocument::getVersionNo)).stream()
                .filter(d -> KnowledgeAccess.canReadDocument(d, who))
                .toList();
        return lookup.toSummaries(versions);
    }

    /** 下载原文：要求可读；机密文档写审计。 */
    public Download download(AuthorizationDto who, Long documentId) {
        KbDocument document = lookup.requireReadable(who, documentId);
        security.auditIfConfidential(document, "下载机密文档");
        return new Download(storageService.load(document.getStoragePath()), document.getFileName());
    }

    /** 预签名下载地址（10 分钟过期），浏览器直连对象存储，大文件不经过 Java 服务。 */
    public String presignedUrl(AuthorizationDto who, Long documentId) {
        KbDocument document = lookup.requireReadable(who, documentId);
        security.auditIfConfidential(document, "生成机密文档下载链接");
        return storageService.presign(document.getStoragePath());
    }

    /** 分页查询并补上知识库名称。条件 SQL 见 KbDocumentMapper.xml#pageDocuments。 */
    private PageResult<DocumentSummaryDto> page(Long ownerId, Long kbId, List<Long> kbIds, String status,
                                                String keyword, long page, long size, DataScopeFilter scope,
                                                Long viewerId, Integer levelCap) {
        IPage<KbDocument> result = documentMapper.pageDocuments(new Page<>(page, size), ownerId, kbId, kbIds,
                normalizeStatus(status), StringUtils.hasText(keyword) ? keyword.strip() : null, scope,
                viewerId, levelCap);
        return PageResult.of(lookup.toSummaries(result.getRecords()), result.getTotal(), page, size);
    }

    /** 状态参数先转成枚举：非法值直接 400，不会把任意字符串带进 SQL。未传时返回 null（不过滤）。 */
    private static String normalizeStatus(String status) {
        if (!StringUtils.hasText(status)) {
            return null;
        }
        try {
            return DocumentStatus.valueOf(status.strip().toUpperCase(Locale.ROOT)).name();
        } catch (IllegalArgumentException e) {
            throw BizException.badRequest("文档状态不合法");
        }
    }

    /**
     * 下载结果。
     *
     * @param resource 对象存储中的文件流
     * @param fileName 原始文件名
     */
    public record Download(Resource resource, String fileName) {
    }
}
