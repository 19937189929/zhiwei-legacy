package com.zhiwei.agent.knowledge.lifecycle;

import com.zhiwei.agent.knowledge.domain.TaskReason;
import com.zhiwei.agent.common.redis.lock.DistributedLock;
import com.zhiwei.agent.knowledge.entity.KbDocument;
import com.zhiwei.agent.knowledge.entity.KbRevisionTask;
import com.zhiwei.agent.knowledge.mapper.KbRevisionTaskMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;

/**
 * 修订任务的三个定时扫描（全部租户，系统上下文，分布式锁保证多实例只跑一份）：
 * <ul>
 *   <li>每小时：差评率高的文档（引用 ≥ 5 次且差评率 ≥ 30%）；</li>
 *   <li>每天：7 天内到期 / 已经过期的文档（过期文档同时被排除出问答检索，见 DocumentService#restrictedDocuments）；</li>
 *   <li>每小时：超期未完成的任务升级给负责人的上级。</li>
 * </ul>
 * 候选查询自带"没有未完成的同类任务"条件，扫描可以随时重跑；运营也可以在控制台手动触发一次。
 */
@Component
public class RevisionTaskJobs {

    private static final Logger log = LoggerFactory.getLogger(RevisionTaskJobs.class);
    static final int MIN_CITES = 5;
    /**
     * 每小时、每天、手动三个扫描入口共用一把锁。去重靠"没有未完成的同类任务"的 NOT EXISTS 子查询，
     * 两轮扫描并发时都看不到对方还没提交的任务，会为同一篇文档建出两个相同的任务；原来三个入口各用一把锁。
     */
    static final String SCAN_LOCK = "revision-task:scan";
    static final int MIN_NEGATIVE_PERCENT = 30;

    private final KbRevisionTaskMapper taskMapper;
    private final RevisionTaskService taskService;
    private final DistributedLock lock;

    public RevisionTaskJobs(KbRevisionTaskMapper taskMapper, RevisionTaskService taskService, DistributedLock lock) {
        this.taskMapper = taskMapper;
        this.taskService = taskService;
        this.lock = lock;
    }

    @Scheduled(cron = "0 23 * * * *")
    public void hourly() {
        lock.tryLock(SCAN_LOCK, Duration.ofMinutes(5)).ifPresent(handle -> {
            try (handle) {
                scanNegative();
                taskService.escalateOverdue();
            }
        });
    }

    @Scheduled(cron = "0 17 8 * * *")
    public void daily() {
        lock.tryLock(SCAN_LOCK, Duration.ofMinutes(5)).ifPresent(handle -> {
            try (handle) {
                scanExpiry();
            }
        });
    }

    /** 手动触发一轮完整扫描，返回各类新建任务数。 */
    public Map<String, Integer> scanAll() {
        return lock.tryLock(SCAN_LOCK, Duration.ofMinutes(5)).map(handle -> {
            try (handle) {
                int negative = scanNegative();
                int[] expiry = scanExpiry();
                int escalated = taskService.escalateOverdue();
                return Map.of("negative", negative, "expiring", expiry[0], "expired", expiry[1], "escalated", escalated);
            }
        }).orElse(Map.of());
    }

    int scanNegative() {
        int created = 0;
        for (KbDocument doc : taskMapper.selectNegativeCandidates(MIN_CITES, MIN_NEGATIVE_PERCENT)) {
            String detail = "被引用 " + doc.getCiteCount() + " 次，其中 " + doc.getNegCount() + " 次所在回答被点踩（"
                    + (doc.getNegCount() * 100 / Math.max(1, doc.getCiteCount())) + "%）。";
            if (taskService.createForDocument(doc, TaskReason.NEGATIVE_FEEDBACK, detail, Duration.ofDays(7)) != null) {
                created++;
            }
        }
        if (created > 0) {
            log.info("revision scan: {} negative-feedback tasks created", created);
        }
        return created;
    }

    int[] scanExpiry() {
        LocalDateTime now = LocalDateTime.now();
        int expiring = 0;
        for (KbDocument doc : taskMapper.selectExpiringCandidates(now, now.plusDays(7))) {
            if (taskService.createForDocument(doc, TaskReason.EXPIRING, "有效期至 " + doc.getExpireAt().toLocalDate()
                    + "，过期后将不再用于回答。", Duration.between(now, doc.getExpireAt())) != null) {
                expiring++;
            }
        }
        int expired = 0;
        for (KbDocument doc : taskMapper.selectExpiredCandidates(now)) {
            if (taskService.createForDocument(doc, TaskReason.EXPIRED, "已于 " + doc.getExpireAt().toLocalDate()
                    + " 过期，当前不再用于回答，请上传新版本或延长有效期。", Duration.ofDays(3)) != null) {
                expired++;
            }
        }
        return new int[]{expiring, expired};
    }
}
