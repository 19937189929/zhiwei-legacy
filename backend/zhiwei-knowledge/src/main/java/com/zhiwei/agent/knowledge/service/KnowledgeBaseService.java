package com.zhiwei.agent.knowledge.service;

import org.springframework.transaction.annotation.Transactional;
import com.zhiwei.agent.common.db.tx.AfterCommit;
import com.zhiwei.agent.common.context.UserContext;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.api.dto.KnowledgeBaseSummaryDto;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.enums.DocumentStatus;
import com.zhiwei.agent.common.redis.RedisKeys;
import com.zhiwei.agent.common.redis.cache.TwoLevelCache;
import com.zhiwei.agent.knowledge.access.KnowledgeAccess;
import com.zhiwei.agent.knowledge.dto.KnowledgeBaseRequest;
import com.zhiwei.agent.knowledge.dto.KnowledgeBaseRow;
import com.zhiwei.agent.knowledge.dto.KnowledgeBaseView;
import com.zhiwei.agent.knowledge.dto.UserBaseRow;
import com.zhiwei.agent.knowledge.entity.KbDocument;
import com.zhiwei.agent.knowledge.entity.KnowledgeBase;
import com.zhiwei.agent.knowledge.lifecycle.KnowledgeGapService;
import com.zhiwei.agent.knowledge.lifecycle.RevisionTaskService;
import com.zhiwei.agent.knowledge.mapper.KbDocumentMapper;
import com.zhiwei.agent.knowledge.mapper.KnowledgeBaseMapper;
import com.zhiwei.agent.knowledge.mq.KnowledgeEventPublisher;
import com.zhiwei.agent.knowledge.stats.KnowledgeBloomFilters;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.List;
import java.util.Locale;

/**
 * 知识库管理。文档清空之前不允许删除知识库，避免出现"库没了，向量还在"的孤儿数据。
 * <p>
 * 访问控制：读 / 写规则统一在 {@link KnowledgeAccess}——知识库可以按部门或全公司共享，
 * 管理者（数据范围覆盖其部门且有编辑权限）可以管理下属的知识库。所有方法都接收调用者的授权快照，
 * 用户端取当前登录用户，内部接口（Agent 工具）取被代理的用户。
 * <p>
 * 缓存：{@link #summary} 是对话服务"每次新建会话都要调一次"的热点接口，完整的读取链路是
 * <b>布隆过滤器 → Caffeine 本地缓存（5 秒）→ Redis（2 分钟）→ MySQL</b>；
 * 文档状态变化、知识库修改 / 删除时主动失效，失效消息通过 Redis Pub/Sub 广播到所有实例的本地缓存。
 * 删除知识库后在 MQ 上发出 {@code knowledge.base.deleted}，对话服务据此归档绑定了它的会话。
 */
@Service
public class KnowledgeBaseService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeBaseService.class);
    /** 知识库摘要的缓存时间。文档状态变化会主动失效，所以不需要很短。 */
    private static final Duration SUMMARY_TTL = Duration.ofMinutes(2);

    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final KbDocumentMapper documentMapper;
    private final TwoLevelCache cache;
    private final KnowledgeEventPublisher publisher;
    private final KnowledgeBloomFilters bloom;
    private final KnowledgeAccess access;
    private final RevisionTaskService revisionTasks;
    private final KnowledgeGapService gapService;

    public KnowledgeBaseService(KnowledgeBaseMapper knowledgeBaseMapper, KbDocumentMapper documentMapper,
                                TwoLevelCache cache, KnowledgeEventPublisher publisher,
                                KnowledgeBloomFilters bloom, KnowledgeAccess access,
                                RevisionTaskService revisionTasks, KnowledgeGapService gapService) {
        this.revisionTasks = revisionTasks;
        this.gapService = gapService;
        this.knowledgeBaseMapper = knowledgeBaseMapper;
        this.documentMapper = documentMapper;
        this.cache = cache;
        this.publisher = publisher;
        this.bloom = bloom;
        this.access = access;
    }

    /**
     * 工作台知识库列表：自己创建的 + 按可见性共享给自己的，按最近修改倒序。
     *
     * @param tab all 全部 / mine 我创建的 / shared 共享给我的
     */
    public List<KnowledgeBaseView> list(AuthorizationDto who, String tab) {
        String normalized = tab == null ? "all" : tab.strip().toLowerCase(Locale.ROOT);
        if (!List.of("all", "mine", "shared").contains(normalized)) {
            throw BizException.badRequest("scope 只能是 all / mine / shared");
        }
        return knowledgeBaseMapper.selectReadable(who.userId(), who.deptPathIds(), normalized).stream()
                .map(row -> toView(row, who))
                .toList();
    }

    /** 新建知识库：所属部门取创建者当前部门；直接共享出去需要共享权限。 */
    public KnowledgeBaseView create(AuthorizationDto who, KnowledgeBaseRequest request) {
        String visibility = request.visibility() == null ? KnowledgeBase.PRIVATE : request.visibility();
        requireSharePermission(who, visibility);
        KnowledgeBase base = new KnowledgeBase();
        base.setOwnerId(who.userId());
        base.setDeptId(who.deptId());
        base.setVisibility(visibility);
        // 冗余名称：创建者展示名来自网关注入的身份头，部门名取授权快照里部门路径的最后一级
        LoginUser login = UserContext.get();
        base.setOwnerName(login == null ? null : login.nickname());
        List<String> chain = who.deptChain();
        base.setDeptName(chain == null || chain.isEmpty() ? null : chain.get(chain.size() - 1));
        base.setName(request.name().strip());
        base.setDescription(request.description() == null ? null : request.description().strip());
        base.setDocumentCount(0);
        // 先生成 ID、写布隆过滤器，再落库：反过来会有"已落库但过滤器里还没有"的窗口，期间正常请求会被误判 404
        base.setId(IdWorker.getId());
        bloom.addBase(base.getId());
        knowledgeBaseMapper.insert(base);
        return view(base, who);
    }

    /** 读取单个知识库，带读权限校验。 */
    public KnowledgeBaseView get(AuthorizationDto who, Long id) {
        return view(requireReadable(who, id), who);
    }

    /** 修改名称与描述（可见性如有传入且变化，按共享规则处理），带写权限校验；修改后失效摘要缓存。 */
    public KnowledgeBaseView update(AuthorizationDto who, Long id, KnowledgeBaseRequest request) {
        KnowledgeBase base = requireWritable(who, id);
        base.setName(request.name().strip());
        base.setDescription(request.description() == null ? null : request.description().strip());
        if (request.visibility() != null && !request.visibility().equals(base.getVisibility())) {
            requireSharePermission(who, request.visibility());
            base.setVisibility(request.visibility());
        }
        // 只更新这几列：updateById 会把读到的 document_count 一起写回，覆盖并发上传 / 删除对计数的修改
        knowledgeBaseMapper.update(null, Wrappers.<KnowledgeBase>lambdaUpdate()
                .set(KnowledgeBase::getName, base.getName())
                .set(KnowledgeBase::getDescription, base.getDescription())
                .set(KnowledgeBase::getVisibility, base.getVisibility())
                .eq(KnowledgeBase::getId, id));
        evictSummary(id);
        return view(base, who);
    }

    /**
     * 修改可见性。改成 DEPT / TENANT 需要共享权限；改回 PRIVATE 只要有写权限即可（收回共享不需要额外授权）。
     * 收回共享后，别人基于该库建的会话不会被删除，但下一次提问时对话服务的访问校验会拒绝。
     */
    public KnowledgeBaseView changeVisibility(AuthorizationDto who, Long id, String visibility) {
        KnowledgeBase base = requireWritable(who, id);
        requireSharePermission(who, visibility);
        knowledgeBaseMapper.update(null, Wrappers.<KnowledgeBase>lambdaUpdate()
                .set(KnowledgeBase::getVisibility, visibility)
                .eq(KnowledgeBase::getId, id));
        base.setVisibility(visibility);
        evictSummary(id);
        log.info("knowledge base visibility changed kb={} -> {} by user={}", id, visibility, who.userId());
        return view(base, who);
    }

    /**
     * 逻辑删除知识库。删除后发出 {@code knowledge.base.deleted}，
     * 对话服务把绑定该知识库的会话标记为归档（只读），并给创建者发站内信。
     *
     * @throws BizException 400：库内仍有文档；403 / 404 见 {@link #requireWritable}
     */
    @Transactional(rollbackFor = Exception.class)
    public void delete(AuthorizationDto who, Long id) {
        KnowledgeBase base = requireWritable(who, id);
        // 锁住知识库行：上传文档在同一把锁里插入文档，删除与上传串行，不会删掉一个正在被上传的库
        if (knowledgeBaseMapper.lockForUpdate(id) == null) {
            throw BizException.notFound("知识库不存在");
        }
        // 按真实行数判断，而不是 document_count 冗余计数：计数一旦漂移（例如重复扣减），
        // 库里还有文档也会被放行删除。这里统计的是全部未删除、未被取代的文档，
        // 包括操作人因密级看不到的机密文档——看不到不代表可以连带删掉。
        // 用当前读（FOR UPDATE）：事务快照可能早于刚提交的上传
        long remaining = documentMapper.countLiveDocumentsForUpdate(id);
        if (remaining > 0) {
            long visible = documentMapper.selectList(Wrappers.<KbDocument>lambdaQuery()
                            .select(KbDocument::getId, KbDocument::getOwnerId, KbDocument::getSecurityLevel)
                            .eq(KbDocument::getKbId, id)
                            .ne(KbDocument::getStatus, DocumentStatus.SUPERSEDED.name())).stream()
                    .filter(d -> KnowledgeAccess.canReadDocument(d, who))
                    .count();
            throw BizException.badRequest(visible == remaining
                    ? "请先删除知识库中的文档"
                    : "知识库中还有 " + (remaining - visible) + " 篇你无权查看的高密级文档，请联系其上传者或更高密级的管理员处理");
        }
        knowledgeBaseMapper.deleteById(id);
        evictSummary(id);
        // 修订任务与知识缺口挂在知识库上：库没了，未完成的任务关闭、待处理的缺口忽略，避免在运营页面留下孤儿记录
        int closed = revisionTasks.closeForKnowledgeBase(id, "知识库已删除");
        int ignored = gapService.ignoreForKnowledgeBase(id);
        publisher.knowledgeBaseDeleted(base.getTenantId(), String.valueOf(id), String.valueOf(base.getOwnerId()),
                base.getName());
        log.info("knowledge base deleted kb={} by user={}, {} tasks closed, {} gaps ignored", id, who.userId(), closed, ignored);
    }

    /** 读取知识库并要求可读：不存在 404，存在但无权 403。 */
    public KnowledgeBase requireReadable(AuthorizationDto who, Long id) {
        KnowledgeBase base = requireExisting(id);
        access.requireRead(base, who);
        return base;
    }

    /** 读取知识库并要求可写。 */
    public KnowledgeBase requireWritable(AuthorizationDto who, Long id) {
        KnowledgeBase base = requireExisting(id);
        access.requireWrite(base, who);
        return base;
    }

    /** 读取知识库，不做权限判断（租户条件仍由拦截器保证）。 */
    public KnowledgeBase requireExisting(Long id) {
        // 布隆过滤器判定一定不存在：直接 404，不访问数据库
        if (!bloom.mightContainBase(id)) {
            throw BizException.notFound("知识库不存在");
        }
        KnowledgeBase base = knowledgeBaseMapper.selectById(id);
        if (base == null) {
            throw BizException.notFound("知识库不存在");
        }
        return base;
    }

    /**
     * 知识库摘要（内部接口）。
     * <p>
     * 带缓存：对话服务每次新建会话、绑定知识库时都要调它；摘要里额外带"可检索文档数"，让对话页可以提示
     * "该知识库暂无可检索文档"。缓存值为 null 时 CacheClient 会写入空值标记，防止用不存在的 ID 反复穿透到 MySQL。
     * 传了 userId 时额外校验该用户能否读取（共享知识库也可以绑定对话），不能读返回 403。
     *
     * @throws BizException 404 不存在；403 无权读取
     */
    public KnowledgeBaseSummaryDto summary(Long id, Long userId) {
        if (!bloom.mightContainBase(id)) {
            throw BizException.notFound("知识库不存在");
        }
        if (userId != null) {
            requireReadable(access.forUser(userId), id);
        }
        KnowledgeBaseSummaryDto cached = cache.get(RedisKeys.kbSummary(id),
                KnowledgeBaseSummaryDto.class, SUMMARY_TTL, () -> loadSummary(id));
        if (cached == null) {
            throw BizException.notFound("知识库不存在");
        }
        return cached;
    }

    /** 删除知识库摘要缓存。文档上传、解析完成、解析失败、删除时由 DocumentService 调用。 */
    public void evictSummary(Long kbId) {
        if (kbId != null) {
            String key = RedisKeys.kbSummary(kbId);
            cache.evict(key);
            // 事务提交后再删一次（延迟双删）：提交前的并发读可能把旧数据重新填进缓存
            AfterCommit.run("evict kb summary " + kbId, () -> cache.evict(key));
        }
    }

    /**
     * 用户可读的知识库概况（含可检索 / 失败文档数）。Agent 的 list_knowledge_bases 工具调用，
     * 让模型能回答"我有哪些知识库""同事共享了哪些库""哪个库里的文档还没解析好"。
     */
    public List<UserBaseRow> overviewOf(AuthorizationDto who) {
        return knowledgeBaseMapper.selectWithReadyCount(who.userId(), who.deptPathIds());
    }

    /** 用户可读的知识库 ID（自己的 + 共享给他的），用于把全文检索限定在可读范围内。 */
    public List<Long> readableIds(AuthorizationDto who) {
        return knowledgeBaseMapper.selectReadableIds(who.userId(), who.deptPathIds());
    }

    /** 回源：查知识库与可检索文档数。不存在返回 null，由 CacheClient 缓存空值。 */
    private KnowledgeBaseSummaryDto loadSummary(Long id) {
        KnowledgeBase base = knowledgeBaseMapper.selectById(id);
        if (base == null) {
            return null;
        }
        long ready = documentMapper.selectCount(Wrappers.<KbDocument>lambdaQuery()
                .eq(KbDocument::getKbId, id)
                .eq(KbDocument::getStatus, "READY"));
        return new KnowledgeBaseSummaryDto(
                String.valueOf(base.getId()),
                base.getName(),
                String.valueOf(base.getOwnerId()),
                base.getDocumentCount() == null ? 0 : base.getDocumentCount(),
                ready);
    }

    private static void requireSharePermission(AuthorizationDto who, String visibility) {
        if (!KnowledgeBase.PRIVATE.equals(visibility) && !who.has(KnowledgeAccess.SHARE_PERMISSION)) {
            throw BizException.forbidden("没有共享知识库的权限");
        }
    }

    /** 实体转视图（单个读取时用，部门与创建者名称不回查）。 */
    public KnowledgeBaseView view(KnowledgeBase base, AuthorizationDto who) {
        return new KnowledgeBaseView(
                String.valueOf(base.getId()),
                base.getName(),
                base.getDescription(),
                base.getDocumentCount() == null ? 0 : base.getDocumentCount(),
                StringUtils.hasText(base.getVisibility()) ? base.getVisibility() : KnowledgeBase.PRIVATE,
                base.getDeptId() == null ? null : String.valueOf(base.getDeptId()),
                base.getDeptName(),
                String.valueOf(base.getOwnerId()),
                base.getOwnerName(),
                base.getOwnerId().equals(who.userId()),
                KnowledgeAccess.canWrite(base, who),
                base.getCreatedAt(),
                base.getUpdatedAt());
    }

    private KnowledgeBaseView toView(KnowledgeBaseRow row, AuthorizationDto who) {
        KnowledgeBase base = new KnowledgeBase();
        base.setOwnerId(row.getOwnerId());
        base.setDeptId(row.getDeptId());
        base.setVisibility(row.getVisibility());
        return new KnowledgeBaseView(
                String.valueOf(row.getId()),
                row.getName(),
                row.getDescription(),
                row.getDocumentCount() == null ? 0 : row.getDocumentCount(),
                row.getVisibility(),
                row.getDeptId() == null ? null : String.valueOf(row.getDeptId()),
                row.getDeptName(),
                String.valueOf(row.getOwnerId()),
                row.getOwnerName(),
                row.getOwnerId().equals(who.userId()),
                KnowledgeAccess.canWrite(base, who),
                row.getCreatedAt(),
                row.getUpdatedAt());
    }
}
