package com.zhiwei.agent.user.service;

import com.zhiwei.agent.common.config.RateLimitProperties;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.common.jwt.JwtProperties;
import com.zhiwei.agent.common.jwt.JwtTokenService;
import com.zhiwei.agent.common.redis.RedisKeys;
import com.zhiwei.agent.common.redis.limit.RedisRateLimiter;
import com.zhiwei.agent.user.dto.LoginRequest;
import com.zhiwei.agent.user.entity.SysTenant;
import com.zhiwei.agent.user.entity.SysUser;
import com.zhiwei.agent.user.mapper.RefreshTokenMapper;
import com.zhiwei.agent.user.mapper.SysUserMapper;
import jakarta.servlet.http.HttpServletResponse;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AuthService 的登录保护单元测试：锁定阈值与锁定后的拒绝行为。锁定与失败计数按"租户 + 用户名"隔离。
 * 全部依赖 Mockito 模拟，不连 Redis，也不需要 Spring 上下文。
 */
@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

    private static final String USERNAME = "alice";
    private static final String PASSWORD_HASH = "$2a$10$hash";
    private static final Long TENANT_ID = 2L;

    @Mock
    private SysUserMapper userMapper;
    @Mock
    private RefreshTokenMapper refreshTokenMapper;
    @Mock
    private QuotaService quotaService;
    @Mock
    private UserService userService;
    @Mock
    private JwtTokenService jwtTokenService;
    @Mock
    private JwtProperties jwtProperties;
    @Mock
    private PasswordEncoder passwordEncoder;
    @Mock
    private RedisRateLimiter redisRateLimiter;
    @Mock
    private StringRedisTemplate redis;
    @Mock
    private ValueOperations<String, String> valueOps;
    @Mock
    private LoginAuditService loginAuditService;
    @Mock
    private HttpServletResponse response;
    @Mock
    private TenantService tenantService;
    @Mock
    private AccountProvisioner provisioner;
    @Mock
    private DeptService deptService;

    private AuthService authService;
    private final RateLimitProperties limits = new RateLimitProperties();
    /** 记录每一步发生在事务内还是事务外，用来断言事务边界。 */
    private final List<String> steps = new ArrayList<>();
    private boolean inTransaction;
    /** 不连数据库的事务模板：只标记"当前在事务里"，回调正常返回即视为提交。 */
    private final TransactionTemplate tx = new TransactionTemplate() {
        @Override
        public <T> T execute(TransactionCallback<T> action) {
            inTransaction = true;
            try {
                TransactionStatus status = new SimpleTransactionStatus();
                return action.doInTransaction(status);
            } finally {
                inTransaction = false;
            }
        }
    };

    /** 登录成功路径用 Lambda 条件更新登录时间，没有 Spring 上下文时要手动登记实体元数据。 */
    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), SysUser.class);
    }

    @BeforeEach
    void setUp() {
        when(redisRateLimiter.tryAcquire(anyString(), anyString(), anyDouble(), anyDouble()))
                .thenReturn(Optional.of(new RedisRateLimiter.Decision(true, 0)));
        authService = new AuthService(userMapper, refreshTokenMapper, quotaService, userService,
                jwtTokenService, jwtProperties, passwordEncoder, redisRateLimiter, redis,
                loginAuditService, tenantService, provisioner, deptService, limits, tx, false);
        SysTenant tenant = new SysTenant();
        tenant.setId(TENANT_ID);
        tenant.setCode("acme");
        tenant.setName("示例科技");
        when(tenantService.requireActiveByCode("acme")).thenReturn(tenant);
    }

    @Test
    void fifthWrongPasswordLocksAccount() {
        SysUser user = enabledUser();
        when(userMapper.selectOne(any())).thenReturn(user);
        when(passwordEncoder.matches("bad", PASSWORD_HASH)).thenReturn(false);
        when(redis.hasKey(RedisKeys.loginLock(TENANT_ID, USERNAME))).thenReturn(false);
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.increment(RedisKeys.loginFailures(TENANT_ID, USERNAME))).thenReturn(5L);

        BizException ex = catchThrowableOfType(
                BizException.class, () -> authService.login(new LoginRequest("acme", USERNAME, "bad"), response));

        assertThat(ex).isNotNull();
        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.ACCOUNT_LOCKED);
        // 达到阈值：写入锁定标记并清空计数，锁定到期后重新获得完整次数
        verify(valueOps).set(RedisKeys.loginLock(TENANT_ID, USERNAME), "1", Duration.ofMinutes(10));
        verify(redis).delete(RedisKeys.loginFailures(TENANT_ID, USERNAME));
    }

    @Test
    void loginRateLimitFollowsConfiguredThresholdWithoutRestart() {
        when(redis.hasKey(RedisKeys.loginLock(TENANT_ID, USERNAME))).thenReturn(true);
        LoginRequest request = new LoginRequest("acme", USERNAME, "correct");

        catchThrowableOfType(BizException.class, () -> authService.login(request, response));
        // 默认阈值：10 次突发、每 10 秒恢复 1 次（改造前写死在代码里的值）
        verify(redisRateLimiter).tryAcquire(eq("login"), anyString(), eq(10.0), eq(0.1));

        // 配置中心热更新后重新绑定：同一个 AuthService 实例，下一次登录就用新阈值
        limits.getLogin().setCapacity(3);
        limits.getLogin().setRefillPerSecond(0.5);
        catchThrowableOfType(BizException.class, () -> authService.login(request, response));
        verify(redisRateLimiter).tryAcquire(eq("login"), anyString(), eq(3.0), eq(0.5));
    }

    @Test
    void lockedAccountRejectsBeforePasswordCheck() {
        when(redis.hasKey(RedisKeys.loginLock(TENANT_ID, USERNAME))).thenReturn(true);

        BizException ex = catchThrowableOfType(
                BizException.class, () -> authService.login(new LoginRequest("acme", USERNAME, "correct"), response));

        assertThat(ex).isNotNull();
        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.ACCOUNT_LOCKED);
        // 已锁定就不必再查库、比密码：省掉一次 BCrypt 计算，也不泄露密码是否正确
        verify(userMapper, never()).selectOne(any());
        verify(passwordEncoder, never()).matches(any(), any());
    }

    /**
     * 回归：登录原来整个方法是一个事务，BCrypt 期间占着连接，审计（REQUIRES_NEW）再借第二个连接，
     * 并发一高连接池自锁。现在 BCrypt 与审计都必须在事务外，事务里只有写库。
     */
    @Test
    void successfulLoginKeepsBcryptAndAuditOutsideTransaction() {
        SysUser user = enabledUser();
        when(userMapper.selectOne(any())).thenReturn(user);
        when(redis.hasKey(RedisKeys.loginLock(TENANT_ID, USERNAME))).thenReturn(false);
        when(passwordEncoder.matches("correct", PASSWORD_HASH)).thenAnswer(inv -> {
            steps.add("bcrypt:" + inTransaction);
            return true;
        });
        when(userMapper.update(any(), any())).thenAnswer(inv -> {
            steps.add("lastLogin:" + inTransaction);
            return 1;
        });
        when(refreshTokenMapper.insert(any(com.zhiwei.agent.user.entity.RefreshToken.class))).thenAnswer(inv -> {
            steps.add("refreshToken:" + inTransaction);
            return 1;
        });
        doAnswer(inv -> steps.add("audit:" + inTransaction))
                .when(loginAuditService).record(any(), anyString(), eq(true), any());
        when(jwtProperties.getRefreshTtl()).thenReturn(Duration.ofDays(7));
        when(jwtTokenService.issueAccessToken(any())).thenReturn("access-token");

        var result = authService.login(new LoginRequest("acme", USERNAME, "correct"), response);

        assertThat(result.accessToken()).isEqualTo("access-token");
        assertThat(steps).containsExactly("bcrypt:false", "lastLogin:true", "refreshToken:true", "audit:false");
    }

    private static SysUser enabledUser() {
        SysUser user = new SysUser();
        user.setId(1L);
        user.setUsername(USERNAME);
        user.setPasswordHash(PASSWORD_HASH);
        user.setRole("USER");
        user.setStatus(1);
        return user;
    }
}
