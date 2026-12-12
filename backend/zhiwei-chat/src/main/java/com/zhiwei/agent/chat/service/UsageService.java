package com.zhiwei.agent.chat.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.zhiwei.agent.api.dto.ChatDailyPoint;
import com.zhiwei.agent.api.dto.ChatStatsDto;
import com.zhiwei.agent.api.dto.UsagePoint;
import com.zhiwei.agent.api.dto.UsageRowDto;
import com.zhiwei.agent.api.dto.UserQuotaDto;
import com.zhiwei.agent.api.dto.UserUsageDto;
import com.zhiwei.agent.api.feign.UserInternalClient;
import com.zhiwei.agent.api.support.Results;
import com.zhiwei.agent.chat.dto.UsageOverview;
import com.zhiwei.agent.chat.dto.UsagePointView;
import com.zhiwei.agent.chat.entity.Feedback;
import com.zhiwei.agent.chat.mapper.ChatMessageMapper;
import com.zhiwei.agent.chat.mapper.ConversationMapper;
import com.zhiwei.agent.chat.mapper.FeedbackMapper;
import com.zhiwei.agent.chat.mapper.UsageDailyMapper;
import com.zhiwei.agent.common.exception.BizException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * 用量记账与统计。
 * <p>
 * 写：每轮成功对话结束后做一次 upsert（INSERT ... ON DUPLICATE KEY UPDATE），
 *     命中唯一键 (stat_date, user_id) 时在原行上累加，不需要先查再写，也不会因并发插出两行。
 *     注意累加不是幂等的：同一轮对话如果被记录两次就会重复计数，所以调用方 ChatService.finish 用 CAS 保证只执行一次。
 * 读：曲线类数据只查聚合表 chat_usage_daily，不扫描消息表；
 *     聚合表里没有记录的日期（当天没人提问）在这里补 0，前端图表的横轴才是连续的。
 */
@Service
public class UsageService {

    private static final Logger log = LoggerFactory.getLogger(UsageService.class);

    /** 统计窗口的最大天数。 */
    private static final int MAX_WINDOW_DAYS = 90;
    /** 点踩对应的评分值。 */
    private static final int NEGATIVE_RATING = -1;

    private final UsageDailyMapper usageMapper;
    private final ConversationMapper conversationMapper;
    private final ChatMessageMapper messageMapper;
    private final FeedbackMapper feedbackMapper;
    /** 用户服务的内部 Feign 客户端，只用于查询额度。 */
    private final UserInternalClient userClient;

    public UsageService(UsageDailyMapper usageMapper,
                        ConversationMapper conversationMapper,
                        ChatMessageMapper messageMapper,
                        FeedbackMapper feedbackMapper,
                        UserInternalClient userClient) {
        this.usageMapper = usageMapper;
        this.conversationMapper = conversationMapper;
        this.messageMapper = messageMapper;
        this.feedbackMapper = feedbackMapper;
        this.userClient = userClient;
    }

    /**
     * 记一轮对话的用量：当天该用户的 messages + 1，Token 累加。
     * 新行的主键用 MyBatis-Plus 的雪花算法生成；命中唯一键走更新时这个 ID 被丢弃。
     * Math.max(0, ...) 防止 Python 上报负数把累计值改小。
     */
    public void record(Long userId, long tokensIn, long tokensOut) {
        usageMapper.upsert(IdWorker.getId(), LocalDate.now(), userId, Math.max(0, tokensIn), Math.max(0, tokensOut));
    }

    /**
     * 运营看板的对话域统计。
     * <p>
     * 返回值里两类口径并存：
     * - messages / tokensIn / tokensOut 及每日曲线：只统计窗口期内；
     * - totalConversations / negativeFeedback / avgLatency：全量统计，不受 days 影响。
     *
     * @param days 统计窗口天数，限制在 1~90，含今天
     */
    public ChatStatsDto stats(int days) {
        DateWindow window = DateWindow.lastDays(days);
        List<DayUsage> usage = window.fill(usageMapper.sumByDate(window.from()).stream()
                .map(row -> new DayUsage(row.date(), row.messages(), row.tokensIn(), row.tokensOut())));
        Map<LocalDate, Long> conversationsByDate = conversationMapper.countByDay(window.from()).stream()
                .collect(Collectors.toMap(ConversationMapper.DayCount::date, ConversationMapper.DayCount::count,
                        (a, b) -> a));

        List<ChatDailyPoint> series = usage.stream()
                .map(day -> new ChatDailyPoint(day.date().toString(),
                        conversationsByDate.getOrDefault(day.date(), 0L),
                        day.messages(), day.tokensIn(), day.tokensOut()))
                .toList();
        long negativeFeedback = feedbackMapper.selectCount(Wrappers.<Feedback>lambdaQuery().eq(Feedback::getRating, -1));

        return new ChatStatsDto(
                conversationMapper.selectCount(null),
                sum(usage, DayUsage::messages),
                sum(usage, DayUsage::tokensIn),
                sum(usage, DayUsage::tokensOut),
                negativeFeedback,
                messageMapper.averageLatency(),
                series);
    }

    /** 用户端"用量"页：当前用户窗口期内的合计与每日明细，空白日期补 0。 */
    public UsageOverview overview(Long userId, int days) {
        List<DayUsage> usage = userUsageByDay(userId, DateWindow.lastDays(days));
        List<UsagePointView> points = usage.stream()
                .map(day -> new UsagePointView(day.date().toString(), day.messages(), day.tokensIn(), day.tokensOut()))
                .toList();
        return new UsageOverview(
                sum(usage, DayUsage::messages), sum(usage, DayUsage::tokensIn), sum(usage, DayUsage::tokensOut),
                points);
    }

    /**
     * Python Agent 的 workspace_usage 工具调用这里，让模型能回答"我这周用了多少"之类的问题。
     * <p>
     * 与 overview 的区别：每日点只给合计 Token（模型不需要区分输入输出），并附带本月额度。
     * 额度查询失败时不报错，额度上限返回 null、已用返回 0，用量部分照常返回。
     */
    public UserUsageDto userUsage(Long userId, int days) {
        List<DayUsage> usage = userUsageByDay(userId, DateWindow.lastDays(days));
        List<UsagePoint> points = usage.stream()
                .map(day -> new UsagePoint(day.date().toString(), day.messages(), day.tokensIn() + day.tokensOut()))
                .toList();
        UserQuotaDto quota = safeQuota(userId);
        return new UserUsageDto(
                sum(usage, DayUsage::messages), sum(usage, DayUsage::tokensIn), sum(usage, DayUsage::tokensOut),
                quota.monthlyLimit(), quota.usedTokens(), points);
    }

    /**
     * 运营导出用的按天、按用户明细，起止日期均包含在内。
     * 日期格式不合法时 LocalDate.parse 抛 DateTimeParseException，由全局异常处理返回 400。
     */
    public List<UsageRowDto> usageRows(String start, String end) {
        LocalDate startDate = LocalDate.parse(start);
        LocalDate endDate = LocalDate.parse(end);
        if (endDate.isBefore(startDate)) {
            throw BizException.badRequest("结束日期不能早于开始日期");
        }
        // 用户名不在对话库中，导出时由运营后台补齐，避免跨库 join
        return usageMapper.rowsBetween(startDate, endDate).stream()
                .map(row -> new UsageRowDto(
                        row.date().toString(),
                        String.valueOf(row.userId()),
                        "",
                        row.messages(),
                        row.tokensIn(),
                        row.tokensOut()))
                .toList();
    }

    /** 单个用户窗口期内的每日用量，空白日期补 0。 */
    private List<DayUsage> userUsageByDay(Long userId, DateWindow window) {
        return window.fill(usageMapper.sumByUserAndDate(userId, window.from()).stream()
                .map(row -> new DayUsage(row.date(), row.messages(), row.tokensIn(), row.tokensOut())));
    }

    /** 查询额度，失败时返回全 0 的占位对象，不让额度服务的故障影响用量查询。 */
    private UserQuotaDto safeQuota(Long userId) {
        try {
            return Results.call(() -> userClient.getQuota(userId));
        } catch (Exception e) {
            log.warn("query quota failed user={}", userId, e);
            return UserQuotaDto.empty(String.valueOf(userId));
        }
    }

    private static long sum(List<DayUsage> usage, ToLongFunction<DayUsage> field) {
        return usage.stream().mapToLong(field).sum();
    }

    /**
     * 某一天的用量。
     *
     * @param date      日期
     * @param messages  完成的对话轮数
     * @param tokensIn  输入 Token
     * @param tokensOut 输出 Token
     */
    private record DayUsage(LocalDate date, long messages, long tokensIn, long tokensOut) {

        static DayUsage empty(LocalDate date) {
            return new DayUsage(date, 0, 0, 0);
        }
    }

    /**
     * 截止到今天（含）的连续日期窗口。
     *
     * @param from 起始日期（含）
     * @param days 窗口天数
     */
    private record DateWindow(LocalDate from, int days) {

        /** 最近 days 天，days 被限制在 1~90；窗口含今天，所以起始日是 today - (days - 1)。 */
        static DateWindow lastDays(int days) {
            int window = Math.clamp(days, 1, MAX_WINDOW_DAYS);
            return new DateWindow(LocalDate.now().minusDays(window - 1L), window);
        }

        /**
         * 按窗口逐日展开：查询结果只包含有数据的日期，这里为缺失的日期补 0，保证返回的序列连续、按日期升序。
         */
        List<DayUsage> fill(Stream<DayUsage> rows) {
            Map<LocalDate, DayUsage> byDate = rows.collect(
                    Collectors.toMap(DayUsage::date, Function.identity(), (a, b) -> a));
            return IntStream.range(0, days)
                    .mapToObj(from::plusDays)
                    .map(date -> byDate.getOrDefault(date, DayUsage.empty(date)))
                    .toList();
        }
    }
}
