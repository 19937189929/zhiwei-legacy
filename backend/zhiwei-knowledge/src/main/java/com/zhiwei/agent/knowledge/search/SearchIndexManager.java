package com.zhiwei.agent.knowledge.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.enums.DocumentStatus;
import com.zhiwei.agent.common.redis.lock.DistributedLock;
import com.zhiwei.agent.knowledge.entity.KbDocument;
import com.zhiwei.agent.knowledge.mapper.KbDocumentMapper;
import com.zhiwei.agent.knowledge.storage.StorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.document.Document;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 全文索引的创建与升级。
 * <p>
 * 读写都经过别名 {@value #ALIAS}，它指向一个带时间戳的物理索引（如 {@code kb_document_20261211083000}）。
 * 映射由应用按 {@link DocumentIndex} 的注解生成，不交给 ES 按第一条数据自动推断——自动推断会把 kbId 这类
 * ID 映射成分词的 text，中文按单字切。标题和正文的分词器：
 * <ul>
 *   <li>ES 装了 IK：入库 {@code ik_max_word}（切得细，召回全），查询 {@code ik_smart}（切得粗，不把"报销"拆成"报""销"去匹配）；</li>
 *   <li>没装：退回 {@code standard}（中文按单字），并告警。</li>
 * </ul>
 * 升级：启动后检查当前索引的映射，与期望不一致（旧版本自动推断的索引、刚装上 IK）就迁移——建新物理索引、
 * 从 MySQL 与对象存储回填全部可检索文档、原子切换别名、删掉旧索引，再补一遍回填期间变化的文档。
 * 迁移期间读写仍落在旧索引上，搜索不中断。多实例用分布式锁只让一个实例迁移。
 */
@Component
public class SearchIndexManager {

    private static final Logger log = LoggerFactory.getLogger(SearchIndexManager.class);

    public static final String ALIAS = "kb_document";
    static final String IK_INDEX_ANALYZER = "ik_max_word";
    static final String IK_SEARCH_ANALYZER = "ik_smart";
    static final String STANDARD = "standard";
    private static final String LOCK = "search-index:migrate";
    private static final Duration LOCK_TTL = Duration.ofMinutes(30);
    private static final int PAGE = 200;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final ElasticsearchOperations operations;
    private final ElasticsearchClient client;
    private final KbDocumentMapper documentMapper;
    private final StorageService storageService;
    private final DistributedLock lock;
    private final ObjectProvider<SearchIndexReconciler> reconciler;

    /** 别名已经指向符合期望的索引：之后的检查和写入前的确认都直接跳过。 */
    private volatile boolean upToDate;

    public SearchIndexManager(ElasticsearchOperations operations, ElasticsearchClient client,
                              KbDocumentMapper documentMapper, StorageService storageService, DistributedLock lock,
                              ObjectProvider<SearchIndexReconciler> reconciler) {
        this.operations = operations;
        this.client = client;
        this.documentMapper = documentMapper;
        this.storageService = storageService;
        this.lock = lock;
        this.reconciler = reconciler;
    }

    /** 启动后在后台检查一次：迁移可能要几分钟，不阻塞启动；ES 不可用时由下面的定时任务重试。 */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        Thread.ofVirtual().name("search-index-upgrade").start(this::upgradeQuietly);
    }

    /** 还没确认就绪时每 5 分钟重试（ES 启动晚于知识服务、上次迁移被别的实例占着锁）。 */
    @Scheduled(initialDelay = 300_000, fixedDelay = 300_000)
    public void retry() {
        if (!upToDate) {
            upgradeQuietly();
        }
    }

    /**
     * 写入前调用：别名和旧索引都不存在（全新部署，或者索引被手工删了）时立即按映射建好，
     * 不能让 ES 按这条数据自动建一个映射不对的索引。已存在（不管是否需要迁移）就直接返回，迁移在后台进行。
     */
    public void ensureExists() {
        if (upToDate) {
            return;
        }
        try {
            if (!client.indices().exists(e -> e.index(ALIAS)).value()) {
                upgrade();
            }
        } catch (Exception e) {
            // 检查失败不拦写入：写入本身会因为同样的原因失败并由调用方处理
            log.warn("check search index failed: {}", e.getMessage());
        }
    }

    private void upgradeQuietly() {
        try {
            upgrade();
        } catch (Exception e) {
            log.warn("search index upgrade failed, will retry: {}", e.getMessage(), e);
        }
    }

    /** 检查并在需要时创建或迁移索引。别的实例正在处理时直接返回，下一轮再看。 */
    synchronized void upgrade() throws Exception {
        if (upToDate) {
            return;
        }
        Optional<DistributedLock.Handle> handle = lock.tryLock(LOCK, LOCK_TTL);
        if (handle.isEmpty()) {
            log.info("search index upgrade is running on another instance");
            return;
        }
        try (DistributedLock.Handle ignored = handle.get()) {
            String analyzer = ikInstalled() ? IK_INDEX_ANALYZER : STANDARD;
            if (STANDARD.equals(analyzer)) {
                log.warn("Elasticsearch has no IK analyzer, full-text search falls back to standard (Chinese by single characters)");
            }
            boolean aliasExists = client.indices().existsAlias(e -> e.name(ALIAS)).value();
            boolean anyExists = client.indices().exists(e -> e.index(ALIAS)).value();
            if (!anyExists) {
                String index = createIndex(analyzer);
                client.indices().updateAliases(u -> u.actions(a -> a.add(add -> add.index(index).alias(ALIAS))));
                log.info("search index created: {} -> {} ({})", ALIAS, index, analyzer);
            } else {
                String current = aliasExists ? currentIndex() : ALIAS;
                if (aliasExists && mappingUpToDate(properties(current), analyzer)) {
                    upToDate = true;
                    return;
                }
                migrate(current, aliasExists, analyzer);
            }
            upToDate = true;
        }
    }

    /** 迁移：新索引回填 → 原子切换别名 → 删旧索引 → 补回填期间的变化 → 对账清理回填期间删掉的文档。 */
    private void migrate(String old, boolean oldIsAliased, String analyzer) throws Exception {
        long started = System.currentTimeMillis();
        LocalDateTime since = LocalDateTime.now().minusMinutes(1);
        String index = createIndex(analyzer);
        log.warn("search index migration started: {} -> {} ({})", old, index, analyzer);
        int copied = backfill(index, null);
        // 一次请求里加别名、去掉旧的：要么都生效要么都不生效，读写不会落空。旧索引是早期自动创建的同名物理索引时，
        // 别名不能和它同名共存，用 remove_index 在同一个原子操作里删掉
        if (oldIsAliased) {
            client.indices().updateAliases(u -> u
                    .actions(a -> a.add(add -> add.index(index).alias(ALIAS)))
                    .actions(a -> a.remove(rm -> rm.index(old).alias(ALIAS))));
            client.indices().delete(d -> d.index(old));
        } else {
            client.indices().updateAliases(u -> u
                    .actions(a -> a.add(add -> add.index(index).alias(ALIAS)))
                    .actions(a -> a.removeIndex(rm -> rm.index(old))));
        }
        // 回填期间新解析、重新切片的文档写进的是旧索引，切换后按修改时间补一遍
        int changed = backfill(index, since);
        // 刚写入的数据约 1 秒后才对 scroll 可见，不刷新的话紧接着的对账扫不到它们
        operations.indexOps(IndexCoordinates.of(index)).refresh();
        reconciler.ifAvailable(r -> {
            try {
                r.reconcile();
            } catch (Exception e) {
                log.warn("reconcile after migration failed, hourly reconcile will clean up: {}", e.getMessage());
            }
        });
        log.warn("search index migration done: {} documents copied, {} re-synced, {} ms",
                copied, changed, System.currentTimeMillis() - started);
    }

    /**
     * 把可检索文档写进指定物理索引。跨租户（索引里混着所有企业的文档），按 ID 游标分页，正文从对象存储读。
     *
     * @param since 不为 null 时只处理这之后修改过的文档
     * @return 写入的文档数；单篇读取失败只记日志并跳过，留给"重建索引"或下次重新解析
     */
    private int backfill(String index, LocalDateTime since) {
        IndexCoordinates target = IndexCoordinates.of(index);
        long cursor = 0;
        int written = 0;
        while (true) {
            final long after = cursor;
            List<KbDocument> page = TenantContext.ignore(() -> documentMapper.selectPage(new Page<>(1, PAGE, false),
                    Wrappers.<KbDocument>lambdaQuery()
                            .eq(KbDocument::getStatus, DocumentStatus.READY.name())
                            .gt(KbDocument::getId, after)
                            .ge(since != null, KbDocument::getUpdatedAt, since)
                            .orderByAsc(KbDocument::getId)).getRecords());
            if (page.isEmpty()) {
                return written;
            }
            List<DocumentIndex> batch = new ArrayList<>(page.size());
            for (KbDocument document : page) {
                try {
                    batch.add(DocumentIndex.of(document, storageService.readExtracted(document.getId())));
                } catch (Exception e) {
                    log.warn("backfill skipped doc={}: {}", document.getId(), e.getMessage());
                }
            }
            if (!batch.isEmpty()) {
                operations.save(batch, target);
                written += batch.size();
            }
            cursor = page.getLast().getId();
        }
    }

    /** 按注解生成映射，标题和正文换成选定的分词器，建一个新的物理索引。 */
    private String createIndex(String analyzer) {
        String index = ALIAS + "_" + LocalDateTime.now().format(STAMP);
        Document mapping = operations.indexOps(DocumentIndex.class).createMapping(DocumentIndex.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> props = (Map<String, Object>) mapping.get("properties");
        String searchAnalyzer = IK_INDEX_ANALYZER.equals(analyzer) ? IK_SEARCH_ANALYZER : STANDARD;
        for (String field : List.of("title", "content")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> spec = (Map<String, Object>) props.get(field);
            spec.put("analyzer", analyzer);
            spec.put("search_analyzer", searchAnalyzer);
        }
        operations.indexOps(IndexCoordinates.of(index)).create(Map.of(), mapping);
        return index;
    }

    private String currentIndex() throws Exception {
        return client.indices().getAlias(g -> g.name(ALIAS)).aliases().keySet().iterator().next();
    }

    private Map<String, Object> properties(String index) {
        Object props = operations.indexOps(IndexCoordinates.of(index)).getMapping().get("properties");
        @SuppressWarnings("unchecked")
        Map<String, Object> map = props instanceof Map<?, ?> ? (Map<String, Object>) props : Map.of();
        return map;
    }

    /** 用 IK 分析一个词：成功说明插件已装上（不同版本的插件列表接口格式不同，直接试最可靠）。 */
    private boolean ikInstalled() {
        try {
            client.indices().analyze(a -> a.analyzer(IK_INDEX_ANALYZER).text("知识库"));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 现有映射是否符合期望：标题和正文的分词器与选定的一致，ID 类字段是 keyword。
     * 早期自动推断的索引两条都不满足；只是刚装上 IK 的话第一条不满足。
     */
    static boolean mappingUpToDate(Map<String, Object> properties, String analyzer) {
        for (String field : List.of("title", "content")) {
            if (!(properties.get(field) instanceof Map<?, ?> spec) || !analyzer.equals(spec.get("analyzer"))) {
                return false;
            }
        }
        for (String field : List.of("kbId", "ownerId")) {
            if (!(properties.get(field) instanceof Map<?, ?> spec) || !"keyword".equals(spec.get("type"))) {
                return false;
            }
        }
        return true;
    }
}
