package com.zhiwei.agent.admin.service;

import org.springframework.transaction.support.TransactionOperations;
import com.zhiwei.agent.common.outbox.OutboxPublisher;
import com.zhiwei.agent.common.context.TenantContext;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.admin.entity.ExportQuota;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import com.zhiwei.agent.admin.dto.ExportTaskView;
import com.zhiwei.agent.admin.entity.ExportTask;
import com.zhiwei.agent.admin.enums.ExportStatus;
import com.zhiwei.agent.admin.enums.ExportType;
import com.zhiwei.agent.admin.mapper.ExportQuotaMapper;
import com.zhiwei.agent.admin.mapper.ExportTaskMapper;
import com.zhiwei.agent.api.dto.UsageRowDto;
import com.zhiwei.agent.api.feign.ChatInternalClient;
import com.zhiwei.agent.api.feign.UserInternalClient;
import com.zhiwei.agent.api.support.Results;
import com.zhiwei.agent.common.api.PageResult;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.common.mq.ExportTaskEvent;
import com.zhiwei.agent.common.mq.MqConstants;
import com.zhiwei.agent.common.storage.ObjectKeys;
import com.zhiwei.agent.common.storage.ObjectStorage;
import com.zhiwei.agent.common.util.Ids;
import com.zhiwei.agent.common.util.Texts;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 导出任务。
 * <p>
 * 为什么走 MQ：用量报表可能跨几十万行，放在 HTTP 线程里会占满 Tomcat；
 * 接口只负责落任务并返回 id，消费端在后台生成文件，前端轮询任务状态。
 * <p>
 * 本轮的改动（三个模块协作，面试可讲点）：
 * <ol>
 *   <li><b>每日次数限制</b>：导出会消耗数据库与对象存储资源，按管理员限制每天 5 次。
 *       Redis 计数负责并发下的原子判断，sys_export_quota 落库负责重启后的对账；</li>
 *   <li><b>文件存 MinIO</b>：CSV 生成后上传对象存储，下载时签发预签名 URL 或流式读取，
 *       不依赖运营后台所在机器的本地磁盘，多实例部署时也不存在"文件在 A 机器上"的问题；</li>
 *   <li><b>跨服务补数据</b>：对话服务提供用量明细但不知道用户名，这里按用户 ID 调用账号服务补齐昵称。</li>
 * </ol>
 */
@Service
public class ExportService {

    private static final Logger log = LoggerFactory.getLogger(ExportService.class);

    /** 不传开始日期时默认导出的天数（含结束日期当天）。 */
    private static final int DEFAULT_RANGE_DAYS = 30;
    /** export_task.error_message 的列宽。 */
    private static final int ERROR_MESSAGE_MAX = 500;
    /** UTF-8 BOM：Excel 依靠它识别 UTF-8 编码的 CSV，否则中文会乱码。 */
    private static final char UTF8_BOM = '﻿';
    private static final String CSV_HEADER = "日期,用户ID,用户名,消息数,输入Token,输出Token";

    private final TransactionOperations transactionTemplate;
    private final ExportTaskMapper taskMapper;
    private final ExportQuotaMapper quotaMapper;
    private final ChatInternalClient chatClient;
    private final UserInternalClient userClient;
    private final OutboxPublisher outbox;
    private final ObjectMapper objectMapper;
    private final ObjectStorage objectStorage;
    private final StringRedisTemplate redis;
    /** 每个管理员每天的导出次数上限，配置项 agent.export.daily-limit。 */
    private final int dailyLimit;

    public ExportService(ExportTaskMapper taskMapper,
                         ExportQuotaMapper quotaMapper,
                         ChatInternalClient chatClient,
                         UserInternalClient userClient,
                         OutboxPublisher outbox,
                         ObjectMapper objectMapper,
                         ObjectStorage objectStorage,
                         StringRedisTemplate redis,
                         @Value("${agent.export.daily-limit:5}") int dailyLimit,
                         TransactionOperations transactionTemplate) {
        this.transactionTemplate = transactionTemplate;
        this.taskMapper = taskMapper;
        this.quotaMapper = quotaMapper;
        this.chatClient = chatClient;
        this.userClient = userClient;
        this.outbox = outbox;
        this.objectMapper = objectMapper;
        this.objectStorage = objectStorage;
        this.redis = redis;
        this.dailyLimit = dailyLimit;
    }

    /**
     * 创建用量导出任务：校验日期 → 检查每日次数 → 落库为 PENDING → 投递 MQ。
     * <p>
     * 日期都不传时默认导出最近 30 天（含今天）；只传结束日期时，开始日期取结束日期前 29 天。
     * 先落库再投递：消费者收到消息时任务一定已存在。投递失败把任务标为 FAILED 并返回错误，
     * 避免留下永远 PENDING 的任务。
     *
     * @param userId 发起导出的管理员 ID
     */
    public ExportTaskView create(Long userId, String start, String end) {
        LocalDate endDate = Texts.isBlank(end) ? LocalDate.now() : LocalDate.parse(end);
        LocalDate startDate = Texts.isBlank(start) ? endDate.minusDays(DEFAULT_RANGE_DAYS - 1L) : LocalDate.parse(start);
        if (endDate.isBefore(startDate)) {
            throw BizException.badRequest("结束日期不能早于开始日期");
        }
        acquireDailySlot(userId);

        ExportTask task = new ExportTask();
        task.setUserId(userId);
        task.setType(ExportType.USAGE.name());
        task.setStatus(ExportStatus.PENDING.name());
        task.setParams(writeParams(new UsageExportParams(startDate.toString(), endDate.toString())));
        task.setCreatedAt(LocalDateTime.now());
        Long tenantId = TenantContext.require();
        try {
            // 任务记录、当天导出次数、导出消息在同一个事务里：原来三步各自提交，
            // 次数 +1 之后插入失败会白占一次额度，任务插入后计数失败则少计一次
            transactionTemplate.executeWithoutResult(status -> {
                taskMapper.insert(task);
                quotaMapper.increment(IdWorker.getId(), userId, LocalDate.now());
                // 导出消息经事务消息表投递，MQ 暂时不可用时由中继重试，任务不会卡在 PENDING
                outbox.publish(MqConstants.EXCHANGE, MqConstants.RK_EXPORT_TASK,
                        new ExportTaskEvent(tenantId, String.valueOf(task.getId()), String.valueOf(userId),
                                ExportType.USAGE.name(), null));
            });
        } catch (RuntimeException e) {
            releaseDailySlot(userId);
            throw e;
        }
        return toView(task);
    }

    /** 导出任务列表，按创建时间倒序，前端轮询它刷新任务状态。 */
    public PageResult<ExportTaskView> page(long page, long size) {
        var result = taskMapper.selectPage(new Page<>(page, size), Wrappers.<ExportTask>lambdaQuery()
                .orderByDesc(ExportTask::getCreatedAt));
        return PageResult.of(result.getRecords().stream().map(this::toView).toList(),
                result.getTotal(), page, size);
    }

    /**
     * 消费端执行。状态机 PENDING -> RUNNING -> DONE / FAILED。
     * <p>
     * 先用 claim 原子地把 PENDING 改成 RUNNING，领取失败（已被处理或正在处理）直接返回，
     * 重复投递、多实例并发消费都不会重复生成文件。
     */
    public void process(Long taskId) {
        if (taskMapper.claim(taskId) == 0) {
            return;
        }
        ExportTask task = taskMapper.selectById(taskId);
        try {
            task.setFilePath(generate(task));
            task.setStatus(ExportStatus.DONE.name());
            task.setFinishedAt(LocalDateTime.now());
            taskMapper.updateById(task);
        } catch (Exception e) {
            log.error("export task failed id={}", taskId, e);
            markFailed(task, e.getMessage() == null ? "生成失败" : e.getMessage());
        }
    }

    /**
     * 下载已完成的导出文件，直接从对象存储流式读出。
     * <p>
     * file_path 存的是对象键（exports/{id}.csv），由服务端生成，不存在路径穿越；
     * 但仍校验状态与键前缀，防止数据库被篡改后读取其他对象。
     */
    public Resource download(Long taskId) {
        ExportTask task = requireDone(taskId);
        return objectStorage.load(task.getFilePath());
    }

    /**
     * 生成预签名下载地址，前端跳转后直接向 MinIO 下载。
     * 文件不经过运营后台，节省 Java 服务的带宽与连接数。
     */
    public String presignedUrl(Long taskId) {
        return objectStorage.presignGet(requireDone(taskId).getFilePath());
    }

    /**
     * 生成 CSV 并上传对象存储，返回对象键。
     * <p>
     * 对话库里没有用户名，这里按用户 ID 逐个调用账号服务补齐；computeIfAbsent 保证每个用户只查一次。
     * 查询失败时用户名留空，不让一个用户的查询失败导致整份报表失败。
     */
    private String generate(ExportTask task) throws IOException {
        UsageExportParams params = objectMapper.readValue(task.getParams(), UsageExportParams.class);
        List<UsageRowDto> rows = Results.call(() -> chatClient.usageRows(params.start(), params.end()));

        Map<String, String> names = new HashMap<>();
        rows.forEach(row -> names.computeIfAbsent(row.userId(), this::lookupNickname));

        StringBuilder csv = new StringBuilder(rows.size() * 64 + 128);
        csv.append(UTF8_BOM).append(CSV_HEADER).append('\n');
        for (UsageRowDto row : rows) {
            csv.append(String.join(",",
                    row.date(),
                    row.userId(),
                    csv(names.get(row.userId())),
                    String.valueOf(row.messages()),
                    String.valueOf(row.tokensIn()),
                    String.valueOf(row.tokensOut()))).append('\n');
        }
        String objectKey = ObjectKeys.export(task.getId());
        objectStorage.putText(objectKey, csv.toString(), "text/csv;charset=utf-8");
        return objectKey;
    }

    /**
     * 每日次数限制。
     * <p>
     * 两道判断：
     * 1. 先查数据库 sys_export_quota（准确，重启后仍然有效）；
     * 2. 再用 Redis INCR 做并发闸门——两个请求同时通过第 1 步时，只有 INCR 结果不超过上限的能继续。
     * Redis 的 key 在当天 23:59:59 过期，不用手动清理。
     *
     * @throws BizException 429 今日次数已用完
     */
    private void acquireDailySlot(Long userId) {
        LocalDate today = LocalDate.now();
        ExportQuota row = quotaMapper.selectOne(Wrappers.<ExportQuota>lambdaQuery()
                .eq(ExportQuota::getUserId, userId)
                .eq(ExportQuota::getStatDate, today));
        int usedInDb = row == null || row.getUsedCount() == null ? 0 : row.getUsedCount();
        if (usedInDb >= dailyLimit) {
            throw new BizException(ErrorCode.RATE_LIMITED,
                    "今日导出次数已用完（每天 " + dailyLimit + " 次），请明天再试");
        }
        String key = com.zhiwei.agent.common.redis.RedisKeys.exportQuota(userId, today);
        Long count;
        try {
            count = redis.opsForValue().increment(key);
            if (count != null && count == 1L) {
                // 每天 0 点重置：TTL = 距今天 23:59:59 的秒数
                long seconds = Math.max(60, Duration.between(LocalDateTime.now(),
                        LocalDateTime.of(today.plusDays(1), LocalTime.MIDNIGHT)).getSeconds());
                redis.expire(key, Duration.ofSeconds(seconds));
            }
        } catch (Exception e) {
            // Redis 不可用时只用数据库判断（第 1 步已经查过），并发下的少量超额可以接受
            log.warn("export quota redis unavailable, fallback to db check user={}", userId, e);
            return;
        }
        if (count != null && count > dailyLimit) {
            try {
                redis.opsForValue().decrement(key);
            } catch (Exception ignored) {
                // 回退失败只影响下一天之前的计数，不影响正确性
            }
            throw new BizException(ErrorCode.RATE_LIMITED,
                    "今日导出次数已用完（每天 " + dailyLimit + " 次），请明天再试");
        }
    }

    /** 落库失败时把 Redis 计数还回去，避免用户白白消耗一次配额。 */
    private void releaseDailySlot(Long userId) {
        try {
            redis.opsForValue().decrement(
                    com.zhiwei.agent.common.redis.RedisKeys.exportQuota(userId, LocalDate.now()));
        } catch (Exception ignored) {
            // 计数偏差会在当天过期后自动消失
        }
    }

    /** 读取已完成的任务，未完成或不存在时抛业务异常。 */
    private ExportTask requireDone(Long taskId) {
        ExportTask task = taskMapper.selectById(taskId);
        if (task == null) {
            throw BizException.notFound("导出任务不存在");
        }
        if (!ExportStatus.DONE.name().equals(task.getStatus()) || task.getFilePath() == null) {
            throw BizException.badRequest("文件尚未生成完成");
        }
        if (!task.getFilePath().startsWith(ObjectKeys.EXPORT)) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "非法导出路径");
        }
        return task;
    }

    /** 查询用户昵称，失败时返回空串。 */
    private String lookupNickname(String userId) {
        try {
            String nickname = Results.call(() -> userClient.getUser(Ids.parse(userId, "userId"))).nickname();
            return nickname == null ? "" : nickname;
        } catch (Exception e) {
            log.warn("export: lookup nickname failed user={}", userId, e);
            return "";
        }
    }

    /** 标记任务失败并写回数据库，失败原因按列宽截断。 */
    private void markFailed(ExportTask task, String reason) {
        task.setStatus(ExportStatus.FAILED.name());
        task.setErrorMessage(Texts.truncate(reason, ERROR_MESSAGE_MAX));
        task.setFinishedAt(LocalDateTime.now());
        taskMapper.updateById(task);
    }

    private String writeParams(UsageExportParams params) {
        try {
            return objectMapper.writeValueAsString(params);
        } catch (JacksonException e) {
            throw new IllegalStateException("serialize export params failed", e);
        }
    }

    /**
     * CSV 字段转义（RFC 4180）：字段内的双引号写成两个双引号；含逗号、引号或换行时整个字段用双引号包起来。
     * <p>
     * 另外防御 CSV 公式注入：以 = + - @ 以及制表符、回车开头的内容会被 Excel 当作公式执行（OWASP CSV Injection），
     * 前面补一个单引号让它按文本显示。
     */
    private String csv(String value) {
        if (Texts.isBlank(value)) {
            return "";
        }
        String safe = "=+-@\t\r".indexOf(value.charAt(0)) >= 0 ? "'" + value : value;
        boolean quote = safe.contains(",") || safe.contains("\"") || safe.contains("\n") || safe.contains("\r");
        return quote ? "\"" + safe.replace("\"", "\"\"") + "\"" : safe;
    }

    private ExportTaskView toView(ExportTask task) {
        return new ExportTaskView(
                String.valueOf(task.getId()),
                task.getType(),
                task.getStatus(),
                task.getErrorMessage(),
                task.getCreatedAt(),
                task.getFinishedAt());
    }

    /**
     * 用量导出参数，序列化后存入 export_task.params。日期用 yyyy-MM-dd 字符串，与对话服务的接口参数格式一致。
     *
     * @param start 开始日期（含）
     * @param end   结束日期（含）
     */
    record UsageExportParams(String start, String end) {
    }
}
