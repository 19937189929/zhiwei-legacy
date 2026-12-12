package com.zhiwei.agent.knowledge.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.api.dto.DocumentSummaryDto;
import com.zhiwei.agent.api.dto.RestrictedDocumentsDto;
import com.zhiwei.agent.api.dto.SearchScopeDto;
import com.zhiwei.agent.common.enums.DocumentStatus;
import com.zhiwei.agent.knowledge.access.KnowledgeAccess;
import com.zhiwei.agent.knowledge.domain.SecurityLevel;
import com.zhiwei.agent.knowledge.entity.KbDocument;
import com.zhiwei.agent.knowledge.mapper.KbDocumentMapper;
import com.zhiwei.agent.knowledge.mq.KnowledgeEventPublisher;
import com.zhiwei.agent.knowledge.search.DocumentSearchService;
import com.zhiwei.agent.knowledge.storage.StorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 文档密级：调整密级、对话前的检索边界、机密文档访问审计。
 */
@Service
public class DocumentSecurityService {

    private static final Logger log = LoggerFactory.getLogger(DocumentSecurityService.class);

    private final KbDocumentMapper documentMapper;
    private final DocumentLookup lookup;
    private final KnowledgeBaseService knowledgeBaseService;
    private final DocumentSearchService searchService;
    private final StorageService storageService;
    private final KnowledgeEventPublisher publisher;
    private final KnowledgeAccess access;

    public DocumentSecurityService(KbDocumentMapper documentMapper, DocumentLookup lookup,
                                   KnowledgeBaseService knowledgeBaseService, DocumentSearchService searchService,
                                   StorageService storageService, KnowledgeEventPublisher publisher,
                                   KnowledgeAccess access) {
        this.access = access;
        this.documentMapper = documentMapper;
        this.lookup = lookup;
        this.knowledgeBaseService = knowledgeBaseService;
        this.searchService = searchService;
        this.storageService = storageService;
        this.publisher = publisher;
    }

    /** 读者可见的最高密级，作为列表查询条件；超级管理员不限（null）。 */
    public static Integer readableLevelCap(AuthorizationDto who) {
        return who.superAdmin() ? null : who.maxSecurityLevel();
    }

    /**
     * 调整文档密级：要求可写、自己能看到这篇文档，且不能设为高于自己可见密级的级别。
     * 改完同步 ES 上的密级字段；涉及机密的调整写审计。
     */
    public DocumentSummaryDto changeLevel(AuthorizationDto who, Long documentId, int code) {
        KbDocument document = lookup.requireEditable(who, documentId);
        access.requireReadDocument(document, who);
        SecurityLevel target = SecurityLevel.of(code);
        target.requireAssignableBy(who);
        SecurityLevel previous = document.securityLevelEnum();
        documentMapper.update(null, Wrappers.<KbDocument>lambdaUpdate()
                .set(KbDocument::getSecurityLevel, target.code())
                .eq(KbDocument::getId, documentId));
        document.setSecurityLevel(target.code());
        if (document.isReady()) {
            try {
                searchService.index(document, storageService.readExtracted(documentId));
            } catch (Exception e) {
                log.warn("reindex after security level change failed doc={}", documentId, e);
            }
        }
        if (previous.isConfidential() || target.isConfidential()) {
            publisher.audit(document.getTenantId(), "调整文档密级", document, previous.code() + " → " + target.code());
        }
        return lookup.toSummary(document);
    }

    /**
     * 某用户在某知识库里的检索边界（对话服务在问答前调用）：
     * <ul>
     *   <li>excluded：这一轮检索必须排除的文档——他看不到的高密级文档，以及此刻不能用于回答的文档
     *       （未解析完成、解析失败、已过期、已被取代）。后者即使向量还留在检索库里，也不能出现在回答中；</li>
     *   <li>confidential：他能看到的机密文档，回答引用时写审计。</li>
     * </ul>
     */
    public RestrictedDocumentsDto restrictedDocuments(AuthorizationDto who, Long kbId) {
        knowledgeBaseService.requireReadable(who, kbId);
        Boundary boundary = classify(who, List.of(kbId));
        return new RestrictedDocumentsDto(boundary.excluded(), boundary.confidential());
    }

    /**
     * 没有绑定知识库的会话的检索范围：用户可读的全部知识库，规则与 {@link #restrictedDocuments} 相同。
     * 可读的库由 SQL 一次算出（自己的、本部门及以下的、全公司公开的），要排除的文档也是一条 IN 查询，
     * 不随库的数量逐个查询。
     */
    public SearchScopeDto searchScope(AuthorizationDto who) {
        List<Long> kbIds = knowledgeBaseService.readableIds(who);
        if (kbIds.isEmpty()) {
            return new SearchScopeDto(List.of(), List.of(), List.of());
        }
        Boundary boundary = classify(who, kbIds);
        return new SearchScopeDto(kbIds.stream().map(String::valueOf).toList(), boundary.excluded(),
                boundary.confidential());
    }

    /** 这些库里需要过问的文档：非公开、已到期、未就绪的才可能被排除或需要审计，其余直接放行。 */
    private Boundary classify(AuthorizationDto who, List<Long> kbIds) {
        LocalDateTime now = LocalDateTime.now();
        List<KbDocument> candidates = documentMapper.selectList(Wrappers.<KbDocument>lambdaQuery()
                .select(KbDocument::getId, KbDocument::getOwnerId, KbDocument::getSecurityLevel,
                        KbDocument::getExpireAt, KbDocument::getStatus)
                .in(KbDocument::getKbId, kbIds)
                .and(w -> w.gt(KbDocument::getSecurityLevel, SecurityLevel.PUBLIC.code())
                        .or().le(KbDocument::getExpireAt, now)
                        .or().ne(KbDocument::getStatus, DocumentStatus.READY.name())));
        List<String> excluded = new ArrayList<>();
        List<String> confidential = new ArrayList<>();
        for (KbDocument doc : candidates) {
            if (!doc.isAnswerableAt(now) || !KnowledgeAccess.canReadDocument(doc, who)) {
                excluded.add(String.valueOf(doc.getId()));
            } else if (doc.isConfidential()) {
                confidential.add(String.valueOf(doc.getId()));
            }
        }
        return new Boundary(excluded, confidential);
    }

    private record Boundary(List<String> excluded, List<String> confidential) {
    }

    /** 机密文档被下载、生成下载链接时写审计。 */
    public void auditIfConfidential(KbDocument document, String action) {
        if (document.isConfidential()) {
            publisher.audit(document.getTenantId(), action, document, null);
        }
    }
}
