package com.zhiwei.agent.knowledge.lifecycle;

import com.zhiwei.agent.knowledge.domain.GapStatus;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zhiwei.agent.common.api.PageResult;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.mq.KnowledgeGapEvent;
import com.zhiwei.agent.common.security.AuthorizationService;
import com.zhiwei.agent.common.security.DataScopeFilter;
import com.zhiwei.agent.common.util.Texts;
import com.zhiwei.agent.knowledge.entity.KbGapQuestion;
import com.zhiwei.agent.knowledge.entity.KbRevisionTask;
import com.zhiwei.agent.knowledge.entity.KnowledgeBase;
import com.zhiwei.agent.knowledge.mapper.KbGapQuestionMapper;
import com.zhiwei.agent.knowledge.mapper.KnowledgeBaseMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.DigestUtils;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 知识缺口：知识库答不上来的问题。
 * <p>
 * 聚合口径是"同一知识库 + 归一化后相同的问题"：去掉标点空白、统一大小写、去掉"请问 / 吗 / 呢"这类语气词后取 MD5。
 * 这是一个刻意简单、可解释的口径——"公司年假怎么算？"和"请问公司年假怎么算"会合并；
 * 语义相近但字面不同的问题不会合并，要做的话可以换成向量聚类，接口不用变。
 */
@Service
public class KnowledgeGapService {

    private static final Pattern NOISE = Pattern.compile("[\\p{Punct}\\p{IsPunctuation}\\s　]+");
    private static final List<String> FILLERS = List.of("请问一下", "请问", "麻烦问下", "想问一下", "想问", "一下",
            "吗", "呢", "呀", "啊", "吧");

    /** 缺口视图。 */
    public record GapView(String id, String kbId, String kbName, String question, String reason, int askCount,
                          String status, String taskId, LocalDateTime firstAskedAt, LocalDateTime lastAskedAt) {
    }

    private final KbGapQuestionMapper gapMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final RevisionTaskService taskService;
    private final AuthorizationService authorizationService;

    public KnowledgeGapService(KbGapQuestionMapper gapMapper, KnowledgeBaseMapper knowledgeBaseMapper,
                               RevisionTaskService taskService, AuthorizationService authorizationService) {
        this.gapMapper = gapMapper;
        this.knowledgeBaseMapper = knowledgeBaseMapper;
        this.taskService = taskService;
        this.authorizationService = authorizationService;
    }

    /** 记录一次（消费者调用，系统上下文，按事件里的租户写入）。 */
    public void record(KnowledgeGapEvent event) {
        String normalized = normalize(event.question());
        if (normalized.length() < 2 || event.knowledgeBaseId() == null || event.tenantId() == null) {
            return;
        }
        KbGapQuestion gap = new KbGapQuestion();
        gap.setId(IdWorker.getId());
        gap.setTenantId(event.tenantId());
        gap.setKbId(Long.valueOf(event.knowledgeBaseId()));
        gap.setFingerprint(fingerprint(normalized));
        gap.setQuestion(Texts.truncate(event.question().strip(), 500));
        gap.setReason(KnowledgeGapEvent.NEGATIVE.equals(event.reason()) ? KnowledgeGapEvent.NEGATIVE : KnowledgeGapEvent.NO_HIT);
        gap.setLastAskedAt(LocalDateTime.ofInstant(Instant.ofEpochMilli(event.occurredAt()), ZoneId.systemDefault()));
        // 知识库已删除时不写（返回 0）：缺口事件是异步的，可能晚于删除到达
        gapMapper.record(gap);
    }

    public PageResult<GapView> page(Long kbId, String status, long page, long size) {
        DataScopeFilter scope = authorizationService.dataScope();
        var result = gapMapper.pageForConsole(new Page<>(page, size), kbId,
                StringUtils.hasText(status) ? status.strip() : null, scope);
        Map<Long, KnowledgeBase> bases = result.getRecords().isEmpty() ? Map.of()
                : knowledgeBaseMapper.selectBatchIds(result.getRecords().stream().map(KbGapQuestion::getKbId)
                .collect(Collectors.toSet())).stream().collect(Collectors.toMap(KnowledgeBase::getId, Function.identity()));
        List<GapView> views = result.getRecords().stream().map(g -> new GapView(String.valueOf(g.getId()),
                String.valueOf(g.getKbId()), bases.containsKey(g.getKbId()) ? bases.get(g.getKbId()).getName() : "",
                g.getQuestion(), g.getReason(), g.getAskCount() == null ? 0 : g.getAskCount(), g.getStatus().name(),
                g.getTaskId() == null ? null : String.valueOf(g.getTaskId()), g.getFirstAskedAt(), g.getLastAskedAt()))
                .toList();
        return PageResult.of(views, result.getTotal(), page, size);
    }

    /** 转成"补充资料"任务，派给知识库创建者。 */
    @Transactional(rollbackFor = Exception.class)
    public String toTask(Long gapId) {
        KbGapQuestion gap = requireVisible(gapId);
        // 先 CAS 抢占"待处理 -> 已转任务"，抢到的请求才建任务：双击不会建出两个任务
        if (gapMapper.changeStatus(gapId, GapStatus.OPEN, GapStatus.TASKED) == 0) {
            throw BizException.badRequest("该问题已经处理过");
        }
        KbRevisionTask task = taskService.createForGap(gap, authorizationService.current().userId());
        gapMapper.update(null, Wrappers.<KbGapQuestion>lambdaUpdate()
                .set(KbGapQuestion::getTaskId, task.getId())
                .eq(KbGapQuestion::getId, gapId));
        return String.valueOf(task.getId());
    }

    public void ignore(Long gapId) {
        requireVisible(gapId);
        // 只能忽略待处理的缺口；原来不检查状态，已转任务的缺口会被改成已忽略、任务关联也被覆盖
        if (gapMapper.changeStatus(gapId, GapStatus.OPEN, GapStatus.IGNORED) == 0) {
            throw BizException.badRequest("该问题已经处理过");
        }
    }

    /** 知识库被删除：库下待处理的缺口统一忽略，不再出现在缺口列表里。 */
    public int ignoreForKnowledgeBase(Long kbId) {
        return gapMapper.update(null, Wrappers.<KbGapQuestion>lambdaUpdate()
                .set(KbGapQuestion::getStatus, GapStatus.IGNORED)
                .eq(KbGapQuestion::getKbId, kbId)
                .eq(KbGapQuestion::getStatus, GapStatus.OPEN));
    }

    private KbGapQuestion requireVisible(Long gapId) {
        KbGapQuestion gap = gapMapper.selectById(gapId);
        if (gap == null) {
            throw BizException.notFound("问题不存在");
        }
        KnowledgeBase base = knowledgeBaseMapper.selectById(gap.getKbId());
        if (base == null || !authorizationService.dataScope().covers(base.getDeptId(), base.getOwnerId())) {
            throw BizException.forbidden("该知识库不在你的管理范围内");
        }
        return gap;
    }

    /** 归一化：小写、去标点空白、去掉常见语气词。 */
    static String normalize(String question) {
        if (question == null) {
            return "";
        }
        String text = NOISE.matcher(question.toLowerCase()).replaceAll("");
        for (String filler : FILLERS) {
            text = text.replace(filler, "");
        }
        return text;
    }

    static String fingerprint(String normalized) {
        return DigestUtils.md5DigestAsHex(normalized.getBytes(StandardCharsets.UTF_8));
    }
}
