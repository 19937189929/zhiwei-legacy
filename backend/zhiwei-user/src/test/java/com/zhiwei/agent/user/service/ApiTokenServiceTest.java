package com.zhiwei.agent.user.service;

import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.user.dto.ApiTokenDtos.Created;
import com.zhiwei.agent.user.dto.ApiTokenDtos.CreateRequest;
import com.zhiwei.agent.user.entity.ApiToken;
import com.zhiwei.agent.user.entity.SysTenant;
import com.zhiwei.agent.user.entity.SysUser;
import com.zhiwei.agent.user.mapper.ApiTokenMapper;
import com.zhiwei.agent.user.support.Hashes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 个人访问令牌：只存摘要、原文只返回一次、校验时重新检查账号与企业状态、失败不泄露原因。
 */
class ApiTokenServiceTest {

    private static final Long USER_ID = 11L;
    private static final Long TENANT_ID = 2L;

    private ApiTokenMapper mapper;
    private UserService userService;
    private TenantService tenantService;
    private ApiTokenService service;

    @BeforeEach
    void setUp() {
        mapper = mock(ApiTokenMapper.class);
        userService = mock(UserService.class);
        tenantService = mock(TenantService.class);
        service = new ApiTokenService(mapper, userService, tenantService);
        SysUser user = new SysUser();
        user.setId(USER_ID);
        user.setTenantId(TENANT_ID);
        user.setUsername("li_na");
        user.setNickname("李娜");
        user.setStatus(1);
        when(userService.requireEnabled(USER_ID)).thenReturn(user);
        SysTenant tenant = new SysTenant();
        tenant.setId(TENANT_ID);
        when(tenantService.requireActive(TENANT_ID)).thenReturn(tenant);
    }

    @Test
    void createStoresOnlyHashAndReturnsPlainTokenOnce() {
        when(mapper.selectCount(any())).thenReturn(0L);

        Created created = service.create(USER_ID, new CreateRequest("Cursor", 30));

        ArgumentCaptor<ApiToken> saved = ArgumentCaptor.forClass(ApiToken.class);
        verify(mapper).insert(saved.capture());
        assertThat(created.token()).startsWith(ApiTokenService.PREFIX).hasSizeGreaterThan(40);
        assertThat(saved.getValue().getTokenHash()).isEqualTo(Hashes.sha256Hex(created.token()));
        assertThat(saved.getValue().getTokenHash()).doesNotContain(created.token());
        assertThat(saved.getValue().getTenantId()).isEqualTo(TENANT_ID);
        assertThat(created.view().tokenPrefix()).isEqualTo(created.token().substring(0, 11));
        assertThat(saved.getValue().getExpiresAt()).isAfter(LocalDateTime.now().plusDays(29));
    }

    @Test
    void createRejectsWhenTooManyActiveTokens() {
        when(mapper.selectCount(any())).thenReturn((long) ApiTokenService.MAX_ACTIVE);

        BizException ex = catchThrowableOfType(BizException.class,
                () -> service.create(USER_ID, new CreateRequest("x", null)));

        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.CONFLICT);
        verify(mapper, never()).insert(any(ApiToken.class));
    }

    @Test
    void verifyReturnsIdentityOfTokenOwner() {
        String token = ApiTokenService.PREFIX + "abc";
        when(mapper.selectOne(any())).thenReturn(stored(token, null, 0));

        ApiTokenService.Identity identity = service.verify(token);

        assertThat(identity.userId()).isEqualTo("11");
        assertThat(identity.tenantId()).isEqualTo("2");
        assertThat(identity.displayName()).isEqualTo("李娜");
    }

    @Test
    void verifyRejectsRevokedExpiredUnknownAndMalformedTokensWithSameError() {
        String token = ApiTokenService.PREFIX + "abc";
        when(mapper.selectOne(any())).thenReturn(stored(token, null, 1));
        assertUnauthorized(token);

        when(mapper.selectOne(any())).thenReturn(stored(token, LocalDateTime.now().minusMinutes(1), 0));
        assertUnauthorized(token);

        when(mapper.selectOne(any())).thenReturn(null);
        assertUnauthorized(token);

        // 不是知微令牌格式（例如误填了 JWT）时不查库
        assertUnauthorized("eyJhbGciOi...");
    }

    @Test
    void verifyRechecksAccountAndTenantStatus() {
        String token = ApiTokenService.PREFIX + "abc";
        when(mapper.selectOne(any())).thenReturn(stored(token, null, 0));
        when(tenantService.requireActive(TENANT_ID)).thenThrow(new BizException(ErrorCode.TENANT_DISABLED));

        assertThatThrownBy(() -> service.verify(token))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.TENANT_DISABLED);
    }

    private void assertUnauthorized(String token) {
        BizException ex = catchThrowableOfType(BizException.class, () -> service.verify(token));
        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.UNAUTHORIZED);
        assertThat(ex.getMessage()).isEqualTo("访问令牌无效");
    }

    private static ApiToken stored(String token, LocalDateTime expiresAt, int revoked) {
        ApiToken record = new ApiToken();
        record.setId(99L);
        record.setUserId(USER_ID);
        record.setTenantId(TENANT_ID);
        record.setTokenHash(Hashes.sha256Hex(token));
        record.setExpiresAt(expiresAt);
        record.setRevoked(revoked);
        record.setLastUsedAt(LocalDateTime.now());
        return record;
    }
}
