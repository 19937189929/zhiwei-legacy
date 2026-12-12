package com.zhiwei.agent.knowledge.service;

import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.api.dto.DocumentSummaryDto;
import com.zhiwei.agent.api.dto.ParseProgressDto;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.knowledge.access.KnowledgeAccess;
import com.zhiwei.agent.knowledge.entity.KbDocument;
import com.zhiwei.agent.knowledge.entity.KnowledgeBase;
import com.zhiwei.agent.knowledge.mapper.KbDocumentMapper;
import com.zhiwei.agent.knowledge.mapper.KnowledgeBaseMapper;
import com.zhiwei.agent.knowledge.stats.KnowledgeBloomFilters;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 按 ID 取文档并做权限校验、实体转 DTO。文档相关的几个服务都经过这里，规则只有一处。
 */
@Component
public class DocumentLookup {

    private final KbDocumentMapper documentMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final KnowledgeBaseService knowledgeBaseService;
    private final KnowledgeBloomFilters bloom;
    private final KnowledgeAccess access;
    private final ParseProgressStore progress;

    public DocumentLookup(KbDocumentMapper documentMapper, KnowledgeBaseMapper knowledgeBaseMapper,
                          KnowledgeBaseService knowledgeBaseService, KnowledgeBloomFilters bloom,
                          KnowledgeAccess access, ParseProgressStore progress) {
        this.documentMapper = documentMapper;
        this.knowledgeBaseMapper = knowledgeBaseMapper;
        this.knowledgeBaseService = knowledgeBaseService;
        this.bloom = bloom;
        this.access = access;
        this.progress = progress;
    }

    /** 按 ID 取文档，不做归属校验（内部调用：Python、运营后台）。布隆过滤器判定一定不存在时不访问数据库。 */
    public KbDocument require(Long documentId) {
        if (!bloom.mightContainDocument(documentId)) {
            throw BizException.notFound("文档不存在");
        }
        KbDocument document = documentMapper.selectById(documentId);
        if (document == null) {
            throw BizException.notFound("文档不存在");
        }
        return document;
    }

    /** 要求对所在知识库可读，且文档密级在读者可见范围内：不存在 404，无权 403。 */
    public KbDocument requireReadable(AuthorizationDto who, Long documentId) {
        KbDocument document = require(documentId);
        knowledgeBaseService.requireReadable(who, document.getKbId());
        access.requireReadDocument(document, who);
        return document;
    }

    /** 要求对所在知识库可写（删除、重试、调整有效期 / 密级、上传新版本）。 */
    public KbDocument requireWritable(AuthorizationDto who, Long documentId) {
        KbDocument document = require(documentId);
        knowledgeBaseService.requireWritable(who, document.getKbId());
        return document;
    }

    /** 可写，并且不是历史版本：被取代的版本只读，只能下载和查看。 */
    public KbDocument requireEditable(AuthorizationDto who, Long documentId) {
        KbDocument document = requireWritable(who, documentId);
        if (document.isSuperseded()) {
            throw BizException.badRequest("这是已被取代的历史版本，只能查看，请在最新版本上操作");
        }
        return document;
    }

    public DocumentSummaryDto toSummary(KbDocument document) {
        return toSummary(document, knowledgeBaseMapper.selectById(document.getKbId()));
    }

    /** 批量转 DTO：一次查出涉及的知识库，避免逐条查询的 N+1；排队 / 解析中的文档附带解析进度。 */
    public List<DocumentSummaryDto> toSummaries(Collection<KbDocument> documents) {
        Map<Long, KnowledgeBase> bases = basesOf(documents);
        Map<Long, ParseProgressDto> progresses = progress.of(documents.stream()
                .filter(d -> d.isPending() || d.isProcessing()).map(KbDocument::getId).toList());
        return documents.stream().map(d -> toSummary(d, bases.get(d.getKbId()), progresses.get(d.getId()))).toList();
    }

    public Map<Long, KnowledgeBase> basesOf(Collection<KbDocument> documents) {
        var ids = documents.stream().map(KbDocument::getKbId).collect(Collectors.toSet());
        return ids.isEmpty() ? Map.of() : knowledgeBaseMapper.selectBatchIds(ids).stream()
                .collect(Collectors.toMap(KnowledgeBase::getId, Function.identity()));
    }

    /** 实体转 DTO；知识库已被删除时名称为空串。 */
    public DocumentSummaryDto toSummary(KbDocument doc, KnowledgeBase base) {
        return toSummary(doc, base, null);
    }

    private DocumentSummaryDto toSummary(KbDocument doc, KnowledgeBase base, ParseProgressDto parseProgress) {
        return new DocumentSummaryDto(
                String.valueOf(doc.getId()),
                String.valueOf(doc.getKbId()),
                base == null ? "" : base.getName(),
                String.valueOf(doc.getOwnerId()),
                doc.getTitle(),
                doc.getFileName(),
                doc.getFileType(),
                doc.fileSizeOrZero(),
                doc.getStatus(),
                doc.securityLevelEnum().code(),
                zeroIfNull(doc.getChunkCount()),
                zeroIfNull(doc.getCharCount()),
                zeroIfNull(doc.getAttempts()),
                doc.getErrorMessage(),
                doc.getCreatedAt(),
                doc.getIndexedAt(),
                zeroIfNull(doc.getCiteCount()),
                zeroIfNull(doc.getNegCount()),
                doc.getVersionNo() == null ? 1 : doc.getVersionNo(),
                String.valueOf(doc.versionGroup()),
                doc.getExpireAt(),
                doc.getTenantId() == null ? null : String.valueOf(doc.getTenantId()),
                parseProgress,
                doc.needsPassword());
    }

    private static int zeroIfNull(Integer value) {
        return value == null ? 0 : value;
    }
}
