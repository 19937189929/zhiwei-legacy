package com.zhiwei.agent.user.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.common.concurrent.ReloadableTokenBuckets;
import com.zhiwei.agent.common.concurrent.TokenBucketRegistry;
import com.zhiwei.agent.common.config.RateLimitProperties;
import com.zhiwei.agent.common.context.TenantContext;
import com.zhiwei.agent.common.enums.Role;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.common.jwt.JwtProperties;
import com.zhiwei.agent.common.jwt.JwtTokenService;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.common.redis.RedisKeys;
import com.zhiwei.agent.common.redis.limit.RedisRateLimiter;
import com.zhiwei.agent.user.dto.LoginRequest;
import com.zhiwei.agent.user.dto.LoginResponse;
import com.zhiwei.agent.user.dto.RegisterRequest;
import com.zhiwei.agent.user.entity.RefreshToken;
import com.zhiwei.agent.user.entity.SysDept;
import com.zhiwei.agent.user.entity.SysRole;
import com.zhiwei.agent.user.entity.SysTenant;
import com.zhiwei.agent.user.entity.SysUser;
import com.zhiwei.agent.user.mapper.RefreshTokenMapper;
import com.zhiwei.agent.user.mapper.SysUserMapper;
import com.zhiwei.agent.user.support.Hashes;
import com.zhiwei.agent.user.support.UserViews;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 认证服务。
 * <p>
 * 设计取舍：
 * - accessToken 无状态、短时效（30 分钟），业务服务验签即可，不需要查库；
 * - refreshToken 落库并轮换，支持主动吊销（改密、停用、退出登录）；
 * - 刷新令牌用 HttpOnly Cookie，JS 拿不到，降低 XSS 盗号风险；
 * - 登录按用户名做集群级限流（Redis 令牌桶，故障时退回进程内），并叠加"连续失败 5 次锁定 10 分钟"，
 *   挡住密码喷洒与暴力破解；
 * - 所有登录结果写入登录审计，审计写入失败不影响登录。
 * <p>
 * 多租户：用户名只在企业内唯一，登录需要"企业编码 + 用户名 + 密码"。先按编码定位租户并检查是否停用 / 到期，
 * 再以该租户身份（TenantContext.callAs）查账号——租户拦截器自动追加 tenant_id 条件，不可能登录到别的企业的同名账号。
 * 限流与锁定的 key 也带租户，A 企业的 alice 输错密码不会锁住 B 企业的 alice。
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    /** 刷新令牌 Cookie 名，AuthController 用 @CookieValue 按这个名字读取。 */
    public static final String REFRESH_COOKIE = "zhiwei_refresh";
    /** Cookie 只在 /api/auth 下发送：普通业务请求不会携带刷新令牌，减少泄露面。 */
    private static final String COOKIE_PATH = "/api/auth";
    /** 生成刷新令牌原文的随机源。SecureRandom 是线程安全的，全局共用一个实例。 */
    private static final SecureRandom RANDOM = new SecureRandom();

    /** 连续失败达到 5 次触发锁定。 */
    private static final long MAX_LOGIN_FAILURES = 5;
    /** 失败计数窗口：15 分钟内累计 5 次即锁定，超过窗口自动清零。 */
    private static final Duration FAILURE_WINDOW = Duration.ofMinutes(15);
    /** 锁定时长。 */
    private static final Duration LOCK_DURATION = Duration.ofMinutes(10);
    /** 未知用户与密码错误共用同一句提示，避免枚举账号。 */
    private static final String BAD_CREDENTIALS = "用户名或密码错误";

    private final SysUserMapper userMapper;
    private final RefreshTokenMapper refreshTokenMapper;
    private final QuotaService quotaService;
    private final UserService userService;
    private final JwtTokenService jwtTokenService;
    private final JwtProperties jwtProperties;
    private final PasswordEncoder passwordEncoder;
    private final RedisRateLimiter redisRateLimiter;
    private final StringRedisTemplate redis;
    private final LoginAuditService loginAuditService;
    private final TenantService tenantService;
    private final AccountProvisioner provisioner;
    private final DeptService deptService;
    /**
     * 登录限流阈值：默认每个用户名 10 次突发、之后每 10 秒恢复 1 次（配置中心 agent.rate-limit.login，支持热更新）。
     * 按用户名而不是 IP，防单账号爆破；IP 维度由网关负责。
     */
    private final RateLimitProperties limits;
    /** 编程式事务：只把写操作包进短事务，BCrypt 与审计都在事务外，见 login 的说明。 */
    private final TransactionTemplate transactionTemplate;
    /**
     * Redis 限流不可用时的进程内兜底。多实例部署时实际放行量会按实例数放大，
     * 但至少单机仍受保护；可用性优先于严格的集群限流。
     */
    private final ReloadableTokenBuckets fallbackLoginGuard = new ReloadableTokenBuckets(50_000);
    /**
     * Cookie 是否带 Secure 标记（只在 HTTPS 下发送）。配置项 agent.auth.cookie-secure，
     * 本地 HTTP 开发时必须为 false，否则浏览器不会保存 Cookie；生产环境走 HTTPS 时应设为 true。
     */
    private final boolean cookieSecure;

    public AuthService(SysUserMapper userMapper, RefreshTokenMapper refreshTokenMapper,
                       QuotaService quotaService, UserService userService,
                       JwtTokenService jwtTokenService, JwtProperties jwtProperties,
                       PasswordEncoder passwordEncoder, RedisRateLimiter redisRateLimiter,
                       StringRedisTemplate redis, LoginAuditService loginAuditService,
                       TenantService tenantService, AccountProvisioner provisioner, DeptService deptService,
                       RateLimitProperties limits, TransactionTemplate transactionTemplate,
                       @Value("${agent.auth.cookie-secure:false}") boolean cookieSecure) {
        this.userMapper = userMapper;
        this.refreshTokenMapper = refreshTokenMapper;
        this.quotaService = quotaService;
        this.userService = userService;
        this.jwtTokenService = jwtTokenService;
        this.jwtProperties = jwtProperties;
        this.passwordEncoder = passwordEncoder;
        this.redisRateLimiter = redisRateLimiter;
        this.redis = redis;
        this.loginAuditService = loginAuditService;
        this.tenantService = tenantService;
        this.provisioner = provisioner;
        this.deptService = deptService;
        this.limits = limits;
        this.transactionTemplate = transactionTemplate;
        this.cookieSecure = cookieSecure;
    }

    /**
     * 注册并直接登录：只允许加入开放了自助注册的企业（sys_tenant.allow_register = 1），
     * 新成员进入企业根部门、角色为普通成员，额度默认不限。
     * 账号、角色、额度、刷新令牌在同一个事务里，任何一步失败整体回滚；审计在提交之后写。
     * 密码加密（BCrypt）在 provisioner.create 里、仍在事务内——注册量远小于登录，且有 Nginx 每 IP 限速，暂不拆。
     */
    public LoginResponse register(RegisterRequest request, HttpServletResponse response) {
        SysTenant tenant = tenantService.requireActiveByCode(request.tenantCode());
        if (tenant.getAllowRegister() == null || tenant.getAllowRegister() == 0) {
            throw BizException.forbidden("该企业未开放自助注册，请联系企业管理员开通账号");
        }
        return TenantContext.callAs(tenant.getId(), () -> {
            SysDept root = deptService.rootDept();
            Long memberRoleId = provisioner.roleIdOf(tenant.getId(), SysRole.MEMBER);
            Issued issued = transactionTemplate.execute(status -> {
                SysUser user = provisioner.create(new AccountProvisioner.NewAccount(
                        tenant.getId(), root == null ? null : root.getId(), request.username(), request.nickname(),
                        request.email(), request.password(), List.of(memberRoleId)));
                return new Issued(user, issueTokens(user, tenant, response));
            });
            // 审计放在事务提交之后：签发失败时注册整体回滚，不应留下"注册成功"的记录
            loginAuditService.record(issued.user(), issued.user().getUsername(), true, "注册");
            return issued.response();
        });
    }

    /**
     * 企业编码 + 用户名 + 密码登录。顺序是：定位租户 → 限流 → 锁定检查 → 校验密码 → 校验状态 → 清除计数 → 记录登录时间 → 签发令牌。
     * <p>
     * 先校验密码再校验停用状态：避免未知密码的人通过"账号已停用"的提示确认账号存在。
     * 锁定检查放在密码之前：既然已经锁定，就不必再消耗一次 BCrypt 计算。
     * <p>
     * 事务边界：整个方法不开事务，查租户、查账号各自用自动提交的连接、用完即还；BCrypt（约几十毫秒 CPU）在事务外执行，
     * 只有"记录登录时间 + 保存刷新令牌"放进一个短事务。原来整个方法是一个事务，BCrypt 期间一直占着连接，
     * 而登录审计是 REQUIRES_NEW、要再借一个连接——并发登录一多，10 个连接全被外层事务占住、都在等第二个连接，
     * 连接池自锁，压测时每秒 100 次登录就有近三成超时失败。
     */
    public LoginResponse login(LoginRequest request, HttpServletResponse response) {
        SysTenant tenant = tenantService.requireActiveByCode(request.tenantCode());
        return TenantContext.callAs(tenant.getId(), () -> doLogin(tenant, request, response));
    }

    private LoginResponse doLogin(SysTenant tenant, LoginRequest request, HttpServletResponse response) {
        String username = request.username().strip();
        // 限流与锁定 key 转小写，防止通过大小写变换绕过同一账号的保护
        String guardKey = username.toLowerCase(Locale.ROOT);
        checkRateLimit(tenant.getId() + ":" + guardKey);

        if (isLocked(tenant.getId(), guardKey)) {
            loginAuditService.record(null, username, false, "账号已锁定");
            throw new BizException(ErrorCode.ACCOUNT_LOCKED, "密码错误次数过多，账号已锁定 10 分钟");
        }

        SysUser user = userMapper.selectOne(Wrappers.<SysUser>lambdaQuery().eq(SysUser::getUsername, username));
        // 用户不存在与密码错误返回同一句提示，避免枚举账号；两种情况都计入失败次数，防止撞库
        if (user == null || !passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            onWrongPassword(tenant.getId(), guardKey, user, username);
        }
        if (user.getStatus() == null || user.getStatus() == 0) {
            loginAuditService.record(user, username, false, "账号停用");
            throw new BizException(ErrorCode.FORBIDDEN, "账号已停用，请联系管理员");
        }

        clearLoginFailures(tenant.getId(), guardKey);
        LoginResponse loginResponse = transactionTemplate.execute(status -> {
            userMapper.update(null, Wrappers.<SysUser>lambdaUpdate()
                    .set(SysUser::getLastLoginAt, LocalDateTime.now())
                    .eq(SysUser::getId, user.getId()));
            return issueTokens(user, tenant, response);
        });
        // 事务提交后再记审计：签发失败时本次登录并未真正完成；审计自己的事务也不会和登录事务同时占两个连接
        loginAuditService.record(user, username, true, null);
        return loginResponse;
    }

    /**
     * 刷新令牌并轮换：旧令牌立即失效。
     * 如果同一个旧令牌被使用两次，说明可能被窃取，后续实现可在此处吊销该用户全部令牌并告警。
     * <p>
     * 并发安全：查询只用于快速排除无效令牌，真正决定能否换新令牌的是带 revoked = 0 条件的原子吊销，
     * 同一个令牌并发使用时只有一个请求能成功。
     * <p>
     * 事务只包住"吊销旧令牌 → 校验账号 → 签发新令牌"：账号已停用等原因失败时吊销一起回滚。
     * 失败与成功的审计都在事务外写，与登录同理，避免一个请求同时占两个连接。
     *
     * @param rawToken Cookie 中的刷新令牌原文；为空说明 Cookie 不存在或已过期
     */
    public LoginResponse refresh(String rawToken, HttpServletResponse response) {
        if (!StringUtils.hasText(rawToken)) {
            loginAuditService.record(null, "-", false, "刷新令牌无效");
            throw new BizException(ErrorCode.REFRESH_TOKEN_INVALID);
        }
        String hash = Hashes.sha256Hex(rawToken);
        RefreshToken stored = refreshTokenMapper.selectOne(Wrappers.<RefreshToken>lambdaQuery()
                .eq(RefreshToken::getTokenHash, hash)
                .eq(RefreshToken::getRevoked, 0)
                .gt(RefreshToken::getExpiresAt, LocalDateTime.now())
                .last("LIMIT 1"));
        // 找不到、已吊销、已过期三种情况统一处理：清掉浏览器里的无效 Cookie，前端收到错误码后跳转登录页
        if (stored == null) {
            clearCookie(response);
            loginAuditService.record(null, "-", false, "刷新令牌无效");
            throw new BizException(ErrorCode.REFRESH_TOKEN_INVALID);
        }
        // 用吊销结果做最终裁决：两个请求同时拿同一个令牌进来时都能查到有效记录，
        // 但 UPDATE ... WHERE revoked = 0 只会让其中一个得到 1，另一个按令牌无效处理，旧令牌只能换一次新令牌。
        // 前端 http.ts 已经把同一页面内的并发刷新合并成一次，这里拦住的是多标签页或重放请求
        Issued issued = transactionTemplate.execute(status -> {
            if (refreshTokenMapper.revokeByHash(hash) == 0) {
                return null;
            }
            // 重新读取账号并校验状态：账号在上次登录后被停用、或所在企业被停用 / 到期时，刷新也必须失败。
            // 同时角色、昵称以数据库最新值为准签发新的访问令牌
            SysUser user = userService.requireEnabled(stored.getUserId());
            SysTenant tenant = tenantService.requireActive(user.getTenantId());
            return TenantContext.callAs(tenant.getId(), () -> new Issued(user, issueTokens(user, tenant, response)));
        });
        if (issued == null) {
            clearCookie(response);
            loginAuditService.record(null, "-", false, "刷新令牌无效");
            throw new BizException(ErrorCode.REFRESH_TOKEN_INVALID);
        }
        SysUser user = issued.user();
        TenantContext.callAs(user.getTenantId(), () -> {
            loginAuditService.record(user, user.getUsername(), true, "刷新令牌");
            return null;
        });
        return issued.response();
    }

    /** 事务里签发的结果：账号用于事务提交后写审计。 */
    private record Issued(SysUser user, LoginResponse response) {
    }

    /** 退出登录：吊销当前设备的刷新令牌并清除 Cookie。访问令牌无状态，会在过期前继续有效，由前端丢弃。 */
    public void logout(String rawToken, HttpServletResponse response) {
        if (StringUtils.hasText(rawToken)) {
            refreshTokenMapper.revokeByHash(Hashes.sha256Hex(rawToken));
        }
        clearCookie(response);
    }

    /**
     * 登录限流。Redis 可用时用集群级令牌桶；不可用时退回进程内令牌桶。
     * 两套实现参数一致，切换对调用方透明。
     */
    private void checkRateLimit(String guardKey) {
        RateLimitProperties.Bucket bucket = limits.getLogin();
        Optional<RedisRateLimiter.Decision> decision =
                redisRateLimiter.tryAcquire("login", guardKey, bucket.getCapacity(), bucket.getRefillPerSecond());
        if (decision.isPresent()) {
            if (!decision.get().allowed()) {
                long wait = Math.max(1, decision.get().waitMillis() / 1000);
                throw new BizException(ErrorCode.RATE_LIMITED, "登录尝试过于频繁，请 " + wait + " 秒后再试");
            }
            return;
        }
        TokenBucketRegistry local = fallbackLoginGuard.registry(bucket);
        if (!local.tryAcquire(guardKey, 1)) {
            long wait = Math.max(1, local.retryAfterMillis(guardKey, 1) / 1000);
            throw new BizException(ErrorCode.RATE_LIMITED, "登录尝试过于频繁，请 " + wait + " 秒后再试");
        }
    }

    /** 账号是否处于锁定中。Redis 异常时按未锁定处理：锁定是附加保护，不能因此拒绝正常登录。 */
    private boolean isLocked(Long tenantId, String guardKey) {
        try {
            return Boolean.TRUE.equals(redis.hasKey(RedisKeys.loginLock(tenantId, guardKey)));
        } catch (Exception e) {
            log.warn("check login lock failed, fall back to unlocked, key={}", guardKey, e);
            return false;
        }
    }

    /**
     * 处理一次密码错误：累加失败次数，达到阈值就锁定账号。
     * <p>
     * 计数与锁定的写入是尽力而为的：Redis 异常时只记日志，仍然按"密码错误"拒绝本次登录，
     * 不会因为限流组件故障把错误密码放行。
     */
    private void onWrongPassword(Long tenantId, String guardKey, SysUser user, String username) {
        boolean locked = false;
        try {
            String failureKey = RedisKeys.loginFailures(tenantId, guardKey);
            Long count = redis.opsForValue().increment(failureKey);
            long failures = count == null ? 1L : count;
            // 只在第一次失败时设置过期时间，避免每次失败都刷新窗口导致计数永不过期
            if (failures == 1L) {
                redis.expire(failureKey, FAILURE_WINDOW);
            }
            if (failures >= MAX_LOGIN_FAILURES) {
                redis.opsForValue().set(RedisKeys.loginLock(tenantId, guardKey), "1", LOCK_DURATION);
                // 计数清零：锁定到期后重新获得 5 次机会，而不是解锁后再错一次就又被锁
                redis.delete(failureKey);
                locked = true;
            }
        } catch (Exception e) {
            log.warn("record login failure failed, key={}", guardKey, e);
        }
        if (locked) {
            loginAuditService.record(user, username, false, "密码错误次数过多，账号已锁定");
            throw new BizException(ErrorCode.ACCOUNT_LOCKED, "密码错误次数过多，账号已锁定 10 分钟");
        }
        loginAuditService.record(user, username, false, "密码错误");
        throw new BizException(ErrorCode.UNAUTHORIZED, BAD_CREDENTIALS);
    }

    /** 登录成功后清除失败计数与锁定标记。失败只记日志，不影响登录结果。 */
    private void clearLoginFailures(Long tenantId, String guardKey) {
        try {
            redis.delete(List.of(RedisKeys.loginFailures(tenantId, guardKey), RedisKeys.loginLock(tenantId, guardKey)));
        } catch (Exception e) {
            log.warn("clear login failures failed, key={}", guardKey, e);
        }
    }

    /** 签发一对令牌：访问令牌放响应体，刷新令牌写入 HttpOnly Cookie。 */
    private LoginResponse issueTokens(SysUser user, SysTenant tenant, HttpServletResponse response) {
        LoginUser loginUser = new LoginUser(user.getId(), user.getTenantId(), user.getUsername(), user.getNickname(),
                Role.of(user.getRole()));
        String accessToken = jwtTokenService.issueAccessToken(loginUser);
        String refreshToken = newRefreshToken(user.getId());
        writeCookie(response, refreshToken);
        return new LoginResponse(accessToken, jwtTokenService.accessTtlSeconds(), UserViews.toProfile(user, tenant.getName()));
    }

    /**
     * 生成并保存刷新令牌：32 字节随机数（256 位熵），URL 安全的 Base64 编码后约 43 个字符。
     * 数据库只保存摘要，原文只通过 Cookie 交给客户端这一次。
     */
    private String newRefreshToken(Long userId) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);

        RefreshToken record = new RefreshToken();
        record.setUserId(userId);
        record.setTokenHash(Hashes.sha256Hex(token));
        record.setExpiresAt(LocalDateTime.now().plus(jwtProperties.getRefreshTtl()));
        record.setRevoked(0);
        record.setCreatedAt(LocalDateTime.now());
        refreshTokenMapper.insert(record);
        return token;
    }

    /**
     * 刷新令牌 Cookie：HttpOnly 防止 JS 读取；SameSite=Lax 让跨站的 POST 请求不带上它，降低 CSRF 风险；
     * maxAge 与令牌有效期一致，过期后浏览器自动删除。
     */
    private void writeCookie(HttpServletResponse response, String token) {
        response.addHeader(HttpHeaders.SET_COOKIE, refreshCookie(token, jwtProperties.getRefreshTtl()).toString());
    }

    /** 清除 Cookie：同名、同 path 并把 maxAge 设为 0，属性不一致时浏览器不会删除原 Cookie。 */
    private void clearCookie(HttpServletResponse response) {
        response.addHeader(HttpHeaders.SET_COOKIE, refreshCookie("", Duration.ZERO).toString());
    }

    /** 写入与清除共用同一套属性，保证清除时能精确覆盖原 Cookie。 */
    private ResponseCookie refreshCookie(String value, Duration maxAge) {
        return ResponseCookie.from(REFRESH_COOKIE, value)
                .httpOnly(true)
                .secure(cookieSecure)
                .sameSite("Lax")
                .path(COOKIE_PATH)
                .maxAge(maxAge)
                .build();
    }
}
