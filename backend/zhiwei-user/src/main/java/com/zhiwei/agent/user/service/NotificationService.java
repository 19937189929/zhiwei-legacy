package com.zhiwei.agent.user.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zhiwei.agent.common.api.PageResult;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.redis.RedisKeys;
import com.zhiwei.agent.common.redis.cache.CacheClient;
import com.zhiwei.agent.user.dto.NotificationView;
import com.zhiwei.agent.user.entity.Notification;
import com.zhiwei.agent.user.entity.SysUser;
import com.zhiwei.agent.user.mapper.NotificationMapper;
import com.zhiwei.agent.user.mapper.SysUserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;

/**
 * 站内通知。写入入口是 MQ 消费者，读取入口是用户端轮询。
 * <p>
 * 未读数是最热的查询：前端每隔几十秒轮询一次，而写入只发生在通知到达时。
 * 所以用 Cache Aside 缓存：读时回源并缓存 30 秒，写时删除缓存。
 * 30 秒的过期意味着即使删除失败，最多 30 秒后也能看到正确值，缓存与数据库不会长期不一致。
 */
@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);
    /** 广播通知最多展开到多少个用户，防止一条误发的广播在通知表里写入过多数据。 */
    private static final int BROADCAST_LIMIT = 5000;
    /** 未读数缓存时间。短 TTL 是这里的一致性与性能折中。 */
    private static final Duration UNREAD_TTL = Duration.ofSeconds(30);

    private final NotificationMapper notificationMapper;
    private final SysUserMapper userMapper;
    private final CacheClient cacheClient;

    public NotificationService(NotificationMapper notificationMapper, SysUserMapper userMapper,
                               CacheClient cacheClient) {
        this.notificationMapper = notificationMapper;
        this.userMapper = userMapper;
        this.cacheClient = cacheClient;
    }

    /**
     * 投递一条通知。userId 不为空时发给单个用户；为空表示租户内广播，给该租户每个正常状态的用户各写一行。
     * 广播逐行插入，用户量大时较慢，目前只在 MQ 消费线程里执行，不影响接口响应。
     * <p>
     * 消费者运行在系统上下文（没有租户），这里以消息里的租户身份执行：查询自动限定在该租户，插入自动补 tenant_id。
     * 旧版本消息没有 tenantId 时，按接收人所属租户处理；租户内广播缺少租户则直接丢弃，绝不能发给全平台。
     *
     * @param tenantId 租户 ID，可能为 null（旧消息）
     * @param userId   接收人 ID 的字符串形式，与 NoticeEvent 保持一致；null 表示广播
     */
    public void deliver(Long tenantId, String userId, String type, String title, String content) {
        Long resolved = tenantId;
        if (resolved == null && userId != null) {
            SysUser receiver = userMapper.selectById(Long.valueOf(userId));
            resolved = receiver == null ? null : receiver.getTenantId();
        }
        if (resolved == null) {
            log.warn("drop notice without tenant: userId={}, title={}", userId, title);
            return;
        }
        TenantContext.runAs(resolved, () -> deliverInTenant(userId, type, title, content));
    }

    private void deliverInTenant(String userId, String type, String title, String content) {
        if (userId != null) {
            Long receiver = Long.valueOf(userId);
            notificationMapper.insert(build(receiver, type, title, content));
            // 单个接收人的未读数变了，删除缓存让下次轮询回源；删除失败也有 30 秒 TTL 兜底
            cacheClient.evict(RedisKeys.noticeUnread(receiver));
            return;
        }
        // 广播：先按一批活跃用户展开。真实产品应走分页游标 + 批量插入，这里限制规模避免误操作打满库。
        List<Long> users = userMapper.selectPage(new Page<>(1, BROADCAST_LIMIT, false),
                        Wrappers.<SysUser>lambdaQuery().select(SysUser::getId).eq(SysUser::getStatus, 1))
                .getRecords().stream().map(SysUser::getId).toList();
        for (Long recipient : users) {
            notificationMapper.insert(build(recipient, type, title, content));
        }
        // 广播不逐个删除未读缓存：收件人可能上万人，逐条 DEL 比让缓存自然过期代价更高
        log.info("broadcast notice delivered to {} users", users.size());
    }

    /** 通知分页：未读在前，同一组内按时间倒序；排序与 idx_notice_user (user_id, read_flag, created_at) 索引一致。 */
    public PageResult<NotificationView> page(Long userId, long page, long size) {
        return page(userId, page, size, false);
    }

    /** @param unreadOnly 只看未读 */
    public PageResult<NotificationView> page(Long userId, long page, long size, boolean unreadOnly) {
        var result = notificationMapper.selectPage(new Page<>(page, size), Wrappers.<Notification>lambdaQuery()
                .eq(Notification::getUserId, userId)
                .eq(unreadOnly, Notification::getReadFlag, 0)
                .orderByAsc(Notification::getReadFlag)
                .orderByDesc(Notification::getCreatedAt));
        List<NotificationView> records = result.getRecords().stream()
                .map(n -> new NotificationView(
                        String.valueOf(n.getId()),
                        n.getType(),
                        n.getTitle(),
                        n.getContent(),
                        n.getReadFlag() != null && n.getReadFlag() == 1,
                        n.getCreatedAt()))
                .toList();
        return PageResult.of(records, result.getTotal(), page, size);
    }

    /**
     * 未读数，前端定时轮询，用于导航栏的角标。
     * CacheClient 会把 Long 以 JSON 形式写入，读到后按 Long 还原；Redis 不可用时自动回源，不影响接口。
     */
    public long unreadCount(Long userId) {
        Long count = cacheClient.getOrLoad(
                RedisKeys.noticeUnread(userId),
                Long.class,
                UNREAD_TTL,
                () -> notificationMapper.selectCount(unreadOf(userId)));
        // 空值直接返回 0：COUNT 查询不会返回 null，这里只防御缓存里读到的异常数据
        return count == null ? 0 : count;
    }

    /**
     * 标记单条已读。条件里同时带 id 和 userId，所以用户只能标记自己的通知；
     * 影响行数为 0 时，无论是 ID 不存在还是属于别人，都统一返回"不存在"，不暴露别人的通知 ID。
     */
    public void markRead(Long userId, Long id) {
        int rows = notificationMapper.update(null, Wrappers.<Notification>lambdaUpdate()
                .set(Notification::getReadFlag, 1)
                .eq(Notification::getId, id)
                .eq(Notification::getUserId, userId));
        if (rows == 0) {
            throw BizException.notFound("通知不存在");
        }
        cacheClient.evict(RedisKeys.noticeUnread(userId));
    }

    /** 全部标为已读，只更新 read_flag = 0 的行，随后删除未读数缓存。 */
    public void markAllRead(Long userId) {
        notificationMapper.update(null, Wrappers.<Notification>lambdaUpdate()
                .set(Notification::getReadFlag, 1)
                .eq(Notification::getUserId, userId)
                .eq(Notification::getReadFlag, 0));
        cacheClient.evict(RedisKeys.noticeUnread(userId));
    }

    /**
     * 未读摘要：未读总数 + 最近 limit 条未读。Agent 的 unread_notifications 工具调用，
     * 让用户可以直接问"我有什么新消息"。总数走缓存，明细直接查库（量很小）。
     */
    public UnreadDigest unreadDigest(Long userId, int limit) {
        List<NotificationView> items = notificationMapper.selectPage(new Page<>(1, Math.clamp(limit, 1, 20), false),
                        unreadOf(userId).orderByDesc(Notification::getCreatedAt))
                .getRecords().stream()
                .map(n -> new NotificationView(String.valueOf(n.getId()), n.getType(), n.getTitle(),
                        n.getContent(), false, n.getCreatedAt()))
                .toList();
        return new UnreadDigest(unreadCount(userId), items);
    }

    /**
     * 未读摘要。
     *
     * @param unread 未读总数
     * @param items  最近的未读通知
     */
    public record UnreadDigest(long unread, List<NotificationView> items) {
    }

    private static com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Notification> unreadOf(Long userId) {
        return Wrappers.<Notification>lambdaQuery()
                .eq(Notification::getUserId, userId)
                .eq(Notification::getReadFlag, 0);
    }

    private Notification build(Long userId, String type, String title, String content) {
        Notification notification = new Notification();
        notification.setUserId(userId);
        notification.setType(type);
        notification.setTitle(title);
        notification.setContent(content);
        notification.setReadFlag(0);
        return notification;
    }
}
