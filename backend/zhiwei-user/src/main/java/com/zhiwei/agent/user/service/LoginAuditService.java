package com.zhiwei.agent.user.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zhiwei.agent.api.dto.LoginHistoryView;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.user.entity.LoginAudit;
import com.zhiwei.agent.user.entity.SysUser;
import com.zhiwei.agent.user.mapper.LoginAuditMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;

/**
 * 登录审计。
 * <p>
 * 审计是旁路：写失败绝不能影响登录本身，所以 record 内部吞掉所有异常只记日志。
 * 客户端 IP / UA 从当前请求上下文读取，调用方不必把 HttpServletRequest 一路透传进 Service。
 */
@Service
public class LoginAuditService {

    private static final Logger log = LoggerFactory.getLogger(LoginAuditService.class);
    /** 与表结构一致：username 64、reason 120、user_agent 255。 */
    private static final int USERNAME_MAX = 64;
    private static final int REASON_MAX = 120;
    private static final int USER_AGENT_MAX = 255;
    /** X-Forwarded-For 是多级代理用逗号分隔的列表，第一段才是真实客户端。 */
    private static final String FORWARDED_FOR = "X-Forwarded-For";
    /** 单次查询条数上限，防止调用方传个巨大的 limit 把表扫一遍。 */
    private static final int MAX_LIMIT = 100;

    private final LoginAuditMapper loginAuditMapper;

    public LoginAuditService(LoginAuditMapper loginAuditMapper) {
        this.loginAuditMapper = loginAuditMapper;
    }

    /**
     * 记录一次登录相关事件。
     * <p>
     * 用 REQUIRES_NEW 开独立事务：调用方的事务回滚时（如注册、刷新令牌在事务里失败），
     * 审计若加入外层事务会一起被撤销，正好丢掉最需要保留的失败记录。
     * <p>
     * 调用方不要在自己的事务里调用：REQUIRES_NEW 会挂起外层事务再借一个连接，一个请求同时占两个连接，
     * 并发高时连接池会自锁（压测里每秒 100 次登录就出现过）。AuthService 都在事务提交后或事务外调用。
     *
     * @param user     账号；用户名不存在时传 null，审计仍会保留用户名快照
     * @param username 登录名快照
     * @param success  是否成功
     * @param reason   失败原因；成功时传 null
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(SysUser user, String username, boolean success, String reason) {
        try {
            HttpServletRequest request = currentRequest();
            LoginAudit audit = new LoginAudit();
            // 租户：优先取账号所属租户，其次取当前上下文（登录时已定位到租户）；都没有时（如刷新令牌无效）记到平台租户
            Long tenantId = user != null && user.getTenantId() != null ? user.getTenantId() : TenantContext.get();
            audit.setTenantId(tenantId == null ? LoginUser.PLATFORM_TENANT_ID : tenantId);
            audit.setUserId(user == null ? null : user.getId());
            audit.setUsername(truncate(username, USERNAME_MAX));
            audit.setSuccess(success ? 1 : 0);
            audit.setReason(truncate(reason, REASON_MAX));
            audit.setIp(request == null ? null : clientIp(request));
            audit.setUserAgent(request == null ? null : truncate(request.getHeader("User-Agent"), USER_AGENT_MAX));
            loginAuditMapper.insert(audit);
        } catch (Exception e) {
            log.warn("write login audit failed, username={}, success={}", username, success, e);
        }
    }

    /**
     * 用户自己的登录历史，按时间倒序。
     *
     * @param userId 用户 ID
     * @param limit  条数，内部夹紧到 1..100
     */
    public List<LoginHistoryView> history(Long userId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, MAX_LIMIT));
        // 不需要总数，Page 第三个参数 false 关闭 COUNT 查询，只生成 LIMIT
        return loginAuditMapper.selectPage(new Page<>(1, safeLimit, false), Wrappers.<LoginAudit>lambdaQuery()
                        .eq(LoginAudit::getUserId, userId)
                        .orderByDesc(LoginAudit::getCreatedAt)
                        .orderByDesc(LoginAudit::getId))
                .getRecords().stream()
                .map(a -> new LoginHistoryView(
                        String.valueOf(a.getId()),
                        a.getSuccess() != null && a.getSuccess() == 1,
                        a.getReason(),
                        a.getIp(),
                        a.getCreatedAt()))
                .toList();
    }

    /** 当前线程绑定的请求；在 MQ 消费者、定时任务等无请求上下文中返回 null。 */
    private static HttpServletRequest currentRequest() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            return attributes.getRequest();
        }
        return null;
    }

    /**
     * 优先取 X-Forwarded-For 首段：服务部署在网关之后，remoteAddr 是网关地址，对审计没有意义。
     * 首段为空（例如代理写入了空值）时退回 remoteAddr。
     */
    private static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader(FORWARDED_FOR);
        if (StringUtils.hasText(forwarded)) {
            String first = forwarded.split(",", 2)[0].strip();
            if (StringUtils.hasText(first)) {
                return truncate(first, 64);
            }
        }
        return truncate(request.getRemoteAddr(), 64);
    }

    /** 按列宽截断，超长会让整条 INSERT 失败，审计丢失比截断更糟。 */
    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
