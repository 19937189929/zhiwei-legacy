package com.zhiwei.agent.knowledge.search;

import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import com.zhiwei.agent.api.dto.DocumentHitDto;
import com.zhiwei.agent.knowledge.entity.KbDocument;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.elasticsearch.client.elc.NativeQuery;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHit;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.data.elasticsearch.core.SearchHitsIterator;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;
import org.springframework.data.elasticsearch.core.query.FetchSourceFilterBuilder;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * ES 读写封装。
 * <p>
 * 只暴露索引、删除、检索，以及给对账用的"列出全部文档 ID"。业务层不直接接触 ElasticsearchOperations，
 * 以后换 OpenSearch 或加向量检索时改动范围可控。
 */
@Service
public class DocumentSearchService {

    private static final Logger log = LoggerFactory.getLogger(DocumentSearchService.class);
    /** 别名：读写都经过它，指向当前的物理索引（见 {@link SearchIndexManager}）。 */
    static final String INDEX = SearchIndexManager.ALIAS;

    private final ElasticsearchOperations operations;
    private final SearchIndexManager indexManager;

    public DocumentSearchService(ElasticsearchOperations operations, SearchIndexManager indexManager) {
        this.operations = operations;
        this.indexManager = indexManager;
    }

    /**
     * 写入或覆盖一篇文档的索引（以文档 ID 为 ES _id，重复写入即更新）。
     *
     * @param content 解析后的全文
     */
    public void index(KbDocument document, String content) {
        // 索引还不存在时先按映射建好：否则 ES 会按第一条数据自动推断映射（分词器、keyword 都不对）
        indexManager.ensureExists();
        operations.save(DocumentIndex.of(document, content), IndexCoordinates.of(INDEX));
    }

    /**
     * 删除一篇文档的索引，失败抛出异常（由调用方决定重试）。文档本来就不在索引里时 ES 返回 not_found，不算失败，
     * 所以重复删除是幂等的。
     */
    public void delete(Long documentId) {
        operations.delete(String.valueOf(documentId), IndexCoordinates.of(INDEX));
    }

    /**
     * 刷新索引，让刚才的写入、删除对搜索和 scroll 立即可见。ES 默认约 1 秒刷新一次，
     * 对账删完残留后调用：否则紧接着的下一轮 scroll 还能看到刚删的条目，会把它们再删一遍、重复计数。
     */
    public void refresh() {
        operations.indexOps(IndexCoordinates.of(INDEX)).refresh();
    }

    /**
     * 尽力删除：失败只记日志。用于删除 / 取代提交后的"快速路径"，让搜索结果尽快不再出现这篇文档；
     * 可靠性不靠它——同一个事务里写进事务消息表的删除事件会由 {@code IndexCleanupConsumer} 带延迟重试地删一次，
     * 再漏掉的由 {@link SearchIndexReconciler} 每小时对账兜底。
     */
    public void deleteQuietly(Long documentId) {
        try {
            delete(documentId);
        } catch (Exception e) {
            log.warn("delete document index failed, cleanup consumer will retry: {}", documentId, e);
        }
    }

    /**
     * 用滚动查询（scroll）分页列出索引里的全部文档 ID，每页交给 {@code pageHandler} 处理。
     * <p>
     * scroll 是开始那一刻的快照，处理过程中删除索引条目不影响后续分页；只取 _id 和一个很短的字段，不取正文。
     * ES 不可用或中途出错直接抛出，已经交出去的页由调用方自己保证处理结果正确（对账按页判断，不会误删）。
     *
     * @param pageSize    每页条数
     * @param pageHandler 处理一页 ID；抛出异常会终止扫描并向上抛
     * @return 扫描到的文档总数
     */
    public long scanIds(int pageSize, Consumer<List<String>> pageHandler) {
        // 新部署还没有任何文档时索引不存在（第一次写入才创建），没有可对账的条目
        if (!operations.indexOps(IndexCoordinates.of(INDEX)).exists()) {
            return 0;
        }
        NativeQuery query = NativeQuery.builder()
                .withQuery(q -> q.matchAll(m -> m))
                // 只要 _id：正文可能有几 MB，取回来既慢又占内存
                .withSourceFilter(new FetchSourceFilterBuilder().withIncludes("kbId").build())
                .withPageable(PageRequest.of(0, pageSize))
                .build();
        long total = 0;
        List<String> page = new ArrayList<>(pageSize);
        try (SearchHitsIterator<DocumentIndex> hits = operations.searchForStream(query, DocumentIndex.class,
                IndexCoordinates.of(INDEX))) {
            while (hits.hasNext()) {
                page.add(hits.next().getId());
                if (page.size() == pageSize) {
                    pageHandler.accept(List.copyOf(page));
                    total += page.size();
                    page.clear();
                }
            }
        }
        if (!page.isEmpty()) {
            pageHandler.accept(List.copyOf(page));
            total += page.size();
        }
        return total;
    }

    /**
     * 全文检索，按 ES 相关度倒序。
     *
     * @param keyword 关键词，为空直接返回空列表
     * @param kbIds   检索范围：调用方已按访问规则算好的可读知识库 ID（自己的 + 共享给自己的），为空直接返回空列表
     * @param limit   期望条数，夹到 1~20
     * @param viewerId 检索人；他自己上传的文档不受密级限制
     * @param maxLevel 检索人的可见密级
     */
    public List<DocumentHitDto> search(String keyword, List<Long> kbIds, int limit, Long viewerId, int maxLevel) {
        if (keyword == null || keyword.isBlank() || kbIds == null || kbIds.isEmpty()) {
            return List.of();
        }
        List<FieldValue> scope = kbIds.stream().map(id -> FieldValue.of(String.valueOf(id))).toList();
        int size = Math.clamp(limit, 1, 20);
        // bool 查询：must 负责打分（标题与正文多字段匹配，标题权重 x2）；
        // filter 只过滤不参与打分，且结果可被 ES 缓存
        Query query = Query.of(q -> q.bool(bool -> {
            bool.must(must -> must.multiMatch(mm -> mm
                    .query(keyword.strip())
                    .fields("title^2", "content")));
            // terms 过滤：文档所在知识库必须在可读范围内。权限判断在 MySQL 侧完成，ES 只做范围过滤，
            // 所以共享 / 收回共享立即生效，不需要重建索引
            bool.filter(filter -> filter.terms(terms -> terms.field("kbId").terms(t -> t.value(scope))));
            // 密级：密级不高于可见密级，或者是自己上传的；旧索引没有密级字段的按"内部"（2）处理
            bool.filter(filter -> filter.bool(level -> {
                level.should(s -> s.range(r -> r.number(n -> n.field("securityLevel").lte((double) maxLevel))));
                level.should(s -> s.term(t -> t.field("ownerId").value(String.valueOf(viewerId))));
                if (maxLevel >= 2) {
                    level.should(s -> s.bool(b -> b.mustNot(m -> m.exists(e -> e.field("securityLevel")))));
                }
                return level.minimumShouldMatch("1");
            }));
            return bool;
        }));

        NativeQuery nativeQuery = NativeQuery.builder()
                .withQuery(query)
                .withPageable(PageRequest.of(0, size))
                .build();

        SearchHits<DocumentIndex> hits = operations.search(nativeQuery, DocumentIndex.class,
                IndexCoordinates.of(INDEX));
        return hits.stream().map(hit -> toHit(hit, keyword)).toList();
    }

    /** 把 ES 命中转成对外 DTO，score 是 ES 的 BM25 相关度分数（没有固定上限，只用于排序）。 */
    private DocumentHitDto toHit(SearchHit<DocumentIndex> hit, String keyword) {
        DocumentIndex source = hit.getContent();
        return new DocumentHitDto(
                source.getId(),
                source.getKbId(),
                source.getTitle(),
                excerpt(source.getContent(), keyword),
                hit.getScore());
    }

    /** 不依赖 ES 高亮，截取关键词附近的文本，前端按纯文本渲染，避免 HTML 注入。 */
    private String excerpt(String content, String keyword) {
        if (content == null || content.isBlank()) {
            return "";
        }
        // 连续空白（含换行）压成一个空格，摘要在列表里单行展示
        String normalized = content.replaceAll("\\s+", " ").strip();
        int index = normalized.toLowerCase().indexOf(keyword.strip().toLowerCase());
        if (index < 0) {
            // 分词命中但原文里没有完整关键词（如多个词分散出现）时，退回取开头 120 字
            return normalized.length() <= 120 ? normalized : normalized.substring(0, 120) + "…";
        }
        // 关键词前取 50 字、后取 90 字作为上下文，被截断的一侧补省略号
        int start = Math.max(0, index - 50);
        int end = Math.min(normalized.length(), index + keyword.length() + 90);
        return (start > 0 ? "…" : "") + normalized.substring(start, end)
                + (end < normalized.length() ? "…" : "");
    }
}
