package com.zhiwei.agent.knowledge.lifecycle;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.zhiwei.agent.knowledge.domain.TaskStatus;
import com.zhiwei.agent.knowledge.domain.TaskReason;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.api.feign.UserInternalClient;
import com.zhiwei.agent.api.support.Results;
import com.zhiwei.agent.common.api.PageResult;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.enums.NoticeType;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.security.AuthorizationService;
import com.zhiwei.agent.common.security.DataScopeFilter;
import com.zhiwei.agent.common.util.Texts;
import com.zhiwei.agent.knowledge.entity.KbDocument;
import com.zhiwei.agent.knowledge.entity.KbGapQuestion;
import com.zhiwei.agent.knowledge.entity.KbRevisionTask;
import com.zhiwei.agent.knowledge.entity.KnowledgeBase;
import com.zhiwei.agent.knowledge.mapper.KbDocumentMapper;
import com.zhiwei.agent.knowledge.mapper.KbRevisionTaskMapper;
import com.zhiwei.agent.knowledge.mapper.KnowledgeBaseMapper;
import com.zhiwei.agent.knowledge.mq.KnowledgeEventPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 文档修订任务：把"知识质量问题"变成有负责人、有期限、会升级的待办。
 * <p>
 * 来源：差评率高（引用 ≥ 5 次且差评率 ≥ 30%）、即将过期 / 已过期、知识缺口（运营一键生成）。
 * 负责人默认是知识库创建者；超期未完成升级通知他的上级负责人（账号服务按部门树找）。
 * 来源文档上传了新版本并解析完成后，相关任务自动完成——闭环在系统里，而不是靠人记着关单。
 * <p>
 * 状态机见 {@link TaskStatus}（每个状态自己声明能去哪），标题见 {@link TaskReason}（每种来源自己写标题）。
 */
@Service
public class RevisionTaskService {

    private static final Logger log = LoggerFactory.getLogger(RevisionTaskService.class);

    /** 任务视图。documentTitle / kbName / assigneeName 来自本服务自己的表（知识库上冗余的创建者名称）。 */
    public record TaskView(String id, String kbId, String kbName, String documentId, String documentTitle,
                           String gapId, String title, String reason, String detail, String status,
                           String assigneeId, String assigneeName, LocalDateTime dueAt, boolean overdue,
                           boolean escalated, String resolution, LocalDateTime createdAt, LocalDateTime finishedAt) {
    }

    private final KbRevisionTaskMapper taskMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final KbDocumentMapper documentMapper;
    private final KnowledgeEventPublisher publisher;
    private final AuthorizationService authorizationService;
    private final UserInternalClient userClient;

    public RevisionTaskService(KbRevisionTaskMapper taskMapper, KnowledgeBaseMapper knowledgeBaseMapper,
                               KbDocumentMapper documentMapper, KnowledgeEventPublisher publisher,
                               AuthorizationService authorizationService, UserInternalClient userClient) {
        this.taskMapper = taskMapper;
        this.knowledgeBaseMapper = knowledgeBaseMapper;
        this.documentMapper = documentMapper;
        this.publisher = publisher;
        this.authorizationService = authorizationService;
        this.userClient = userClient;
    }

    // ------------------------------------------------------------------ 创建

    /**
     * 为文档创建一条任务（系统上下文调用，按文档所属租户写入）。已有同类未完成任务时不重复创建。
     *
     * @return 新任务；已存在时返回 null
     */
    public KbRevisionTask createForDocument(KbDocument doc, TaskReason reason, String detail, Duration due) {
        return TenantContext.callAs(doc.getTenantId(), () -> {
            boolean exists = taskMapper.exists(Wrappers.<KbRevisionTask>lambdaQuery()
                    .eq(KbRevisionTask::getDocumentId, doc.getId())
                    .eq(KbRevisionTask::getReason, reason)
                    .in(KbRevisionTask::getStatus, TaskStatus.activeStatuses()));
            if (exists) {
                return null;
            }
            KnowledgeBase base = knowledgeBaseMapper.selectById(doc.getKbId());
            if (base == null) {
                return null;
            }
            KbRevisionTask task = newTask(doc.getTenantId(), base, reason, doc.getTitle(), detail, due);
            task.setDocumentId(doc.getId());
            taskMapper.insert(task);
            publisher.notify(doc.getTenantId(), task.getAssigneeId(), NoticeType.KNOWLEDGE, "新的文档修订任务",
                    task.getTitle() + "，请在 " + task.getDueAt().toLocalDate() + " 前处理。");
            log.info("revision task created tenant={} doc={} reason={}", doc.getTenantId(), doc.getId(), reason);
            return task;
        });
    }

    /** 知识缺口转任务：派给知识库创建者，7 天内补充资料。 */
    public KbRevisionTask createForGap(KbGapQuestion gap, Long creatorId) {
        KnowledgeBase base = knowledgeBaseMapper.selectById(gap.getKbId());
        if (base == null) {
            throw BizException.notFound("知识库不存在");
        }
        KbRevisionTask task = newTask(gap.getTenantId(), base, TaskReason.KNOWLEDGE_GAP, gap.getQuestion(),
                "该问题被问了 " + gap.getAskCount() + " 次，知识库中没有能引用的内容。", Duration.ofDays(7));
        task.setGapId(gap.getId());
        task.setCreatorId(creatorId);
        taskMapper.insert(task);
        publisher.notify(gap.getTenantId(), task.getAssigneeId(), NoticeType.KNOWLEDGE, "新的资料补充任务",
                task.getTitle());
        return task;
    }

    /** 新任务：待处理，派给知识库创建者；标题由任务来源根据 subject（文档标题或用户问题）生成。 */
    private static KbRevisionTask newTask(Long tenantId, KnowledgeBase base, TaskReason reason, String subject,
                                          String detail, Duration due) {
        KbRevisionTask task = new KbRevisionTask();
        task.setTenantId(tenantId);
        task.setKbId(base.getId());
        task.setTitle(Texts.truncate(reason.titleFor(subject), 200));
        task.setReason(reason);
        task.setDetail(Texts.truncate(detail, 1000));
        task.setStatus(TaskStatus.OPEN);
        task.setAssigneeId(base.getOwnerId());
        task.setDueAt(LocalDateTime.now().plus(due));
        task.setEscalated(0);
        return task;
    }

    // ------------------------------------------------------------------ 查询与处理

    /** 控制台：数据范围内的任务。 */
    public PageResult<TaskView> pageForConsole(String status, String reason, long page, long size) {
        DataScopeFilter scope = authorizationService.dataScope();
        var result = taskMapper.pageForConsole(new Page<>(page, size), blankToNull(status), blankToNull(reason), scope);
        return PageResult.of(toViews(result.getRecords()), result.getTotal(), page, size);
    }

    /** 工作台：派给我的任务。 */
    public PageResult<TaskView> pageMine(String status, long page, long size) {
        Long me = authorizationService.current().userId();
        var result = taskMapper.pageMine(new Page<>(page, size), me, blankToNull(status));
        return PageResult.of(toViews(result.getRecords()), result.getTotal(), page, size);
    }

    /**
     * 处理任务。负责人本人可以处理；其他人需要"处理任务"权限且数据范围覆盖任务所属知识库的部门。
     */
    public TaskView transition(Long taskId, TaskStatus target, String resolution) {
        KbRevisionTask task = taskMapper.selectById(taskId);
        if (task == null) {
            throw BizException.notFound("任务不存在");
        }
        AuthorizationDto who = authorizationService.current();
        if (!task.isAssignedTo(who.userId())) {
            KnowledgeBase base = knowledgeBaseMapper.selectById(task.getKbId());
            DataScopeFilter scope = authorizationService.dataScope();
            if (!who.has("console:task:handle") || base == null || !scope.covers(base.getDeptId(), base.getOwnerId())) {
                throw BizException.forbidden("只有负责人或有处理权限的管理者可以处理该任务");
            }
        }
        task.getStatus().requireTransitionTo(target);
        String note = resolution == null ? null : Texts.truncate(resolution, 500);
        // 按读到的状态 CAS：期间任务被系统自动完成、或被别人处理过，就拒绝而不是覆盖
        if (taskMapper.transition(taskId, task.getStatus(), target, note) == 0) {
            throw BizException.badRequest("任务状态已变化，请刷新后重试");
        }
        return toViews(List.of(taskMapper.selectById(taskId))).get(0);
    }

    /** 文档出了新版本：它名下未完成的修订任务自动完成。 */
    public int completeForDocument(KbDocument oldVersion, String resolution) {
        return TenantContext.callAs(oldVersion.getTenantId(), () -> finishActive(TaskStatus.DONE, resolution,
                Wrappers.<KbRevisionTask>lambdaUpdate().eq(KbRevisionTask::getDocumentId, oldVersion.getId())));
    }

    /** 文档被删除：它名下未完成的修订任务关闭（不是"完成"——问题没有被修复，只是对象不存在了）。 */
    public int closeForDocument(Long documentId, String resolution) {
        return finishActive(TaskStatus.CLOSED, resolution,
                Wrappers.<KbRevisionTask>lambdaUpdate().eq(KbRevisionTask::getDocumentId, documentId));
    }

    /** 知识库被删除：库下所有未完成的任务（含不挂文档的知识缺口任务）关闭。 */
    public int closeForKnowledgeBase(Long kbId, String resolution) {
        return finishActive(TaskStatus.CLOSED, resolution,
                Wrappers.<KbRevisionTask>lambdaUpdate().eq(KbRevisionTask::getKbId, kbId));
    }

    /** 把范围内所有未完成的任务批量结束到 terminal（DONE / CLOSED）；已结束的任务不受影响，不会被改写。 */
    private int finishActive(TaskStatus terminal, String resolution, LambdaUpdateWrapper<KbRevisionTask> scope) {
        if (terminal.isActive()) {
            throw new IllegalArgumentException("not a terminal status: " + terminal);
        }
        return taskMapper.update(null, scope
                .set(KbRevisionTask::getStatus, terminal)
                .set(KbRevisionTask::getResolution, resolution)
                .set(KbRevisionTask::getFinishedAt, LocalDateTime.now())
                .in(KbRevisionTask::getStatus, TaskStatus.activeStatuses()));
    }

    /** 超期升级：通知负责人的上级（每个任务只升级一次，CAS 保证多实例不重复）。 */
    public int escalateOverdue() {
        int count = 0;
        for (KbRevisionTask task : taskMapper.selectOverdue(LocalDateTime.now())) {
            if (taskMapper.markEscalated(task.getId()) == 0) {
                continue;
            }
            count++;
            TenantContext.runAs(task.getTenantId(), () -> {
                String leader = null;
                try {
                    leader = Results.call(() -> userClient.leaderOf(task.getAssigneeId()));
                } catch (Exception e) {
                    log.warn("lookup leader of {} failed: {}", task.getAssigneeId(), e.getMessage());
                }
                publisher.notify(task.getTenantId(), task.getAssigneeId(), NoticeType.KNOWLEDGE, "修订任务已超期",
                        task.getTitle() + "（截止 " + task.getDueAt().toLocalDate() + "）已超期，已同步给你的上级。");
                if (leader != null) {
                    publisher.notify(task.getTenantId(), Long.valueOf(leader), NoticeType.KNOWLEDGE, "下属的修订任务超期",
                            task.getTitle() + "（截止 " + task.getDueAt().toLocalDate() + "）仍未完成，请关注。");
                }
            });
        }
        return count;
    }

    // ------------------------------------------------------------------ 视图

    private List<TaskView> toViews(List<KbRevisionTask> tasks) {
        if (tasks.isEmpty()) {
            return List.of();
        }
        Map<Long, KnowledgeBase> bases = knowledgeBaseMapper.selectBatchIds(
                        tasks.stream().map(KbRevisionTask::getKbId).collect(Collectors.toSet())).stream()
                .collect(Collectors.toMap(KnowledgeBase::getId, Function.identity()));
        Set<Long> docIds = tasks.stream().map(KbRevisionTask::getDocumentId).filter(java.util.Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, String> titles = docIds.isEmpty() ? Map.of() : documentMapper.selectBatchIds(docIds).stream()
                .collect(Collectors.toMap(KbDocument::getId, KbDocument::getTitle));
        LocalDateTime now = LocalDateTime.now();
        return tasks.stream().map(t -> {
            KnowledgeBase base = bases.get(t.getKbId());
            String assigneeName = base != null && t.isAssignedTo(base.getOwnerId()) ? base.getOwnerName() : null;
            return new TaskView(String.valueOf(t.getId()), String.valueOf(t.getKbId()), base == null ? "" : base.getName(),
                    t.getDocumentId() == null ? null : String.valueOf(t.getDocumentId()),
                    t.getDocumentId() == null ? null : titles.get(t.getDocumentId()),
                    t.getGapId() == null ? null : String.valueOf(t.getGapId()),
                    t.getTitle(), t.getReason().name(), t.getDetail(), t.getStatus().name(),
                    String.valueOf(t.getAssigneeId()), assigneeName, t.getDueAt(), t.isOverdueAt(now),
                    t.wasEscalated(), t.getResolution(), t.getCreatedAt(),
                    t.getFinishedAt());
        }).toList();
    }

    private static String blankToNull(String value) {
        return StringUtils.hasText(value) ? value.strip() : null;
    }
}
