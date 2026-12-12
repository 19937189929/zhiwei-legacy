package com.zhiwei.agent.common.security;

import tools.jackson.databind.ObjectMapper;
import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.common.redis.RedisKeys;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 授权快照缓存：版本号变化（权限被别的服务修改）后，本地缓存也必须立即失效。
 */
class AuthorizationServiceTest {

    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> ops = mock(ValueOperations.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final AtomicInteger loads = new AtomicInteger();

    private AuthorizationService service(Set<String> permissions) {
        when(redis.opsForValue()).thenReturn(ops);
        return new AuthorizationService(redis, new ObjectMapper(), userId -> {
            loads.incrementAndGet();
            return new AuthorizationDto(userId, 2L, 2004L, false, List.of("MEMBER"), permissions, "SELF", false,
                    List.of(), List.of(), List.of(), 2, 0);
        });
    }

    @Test
    void localHitIsReusedWhileVersionUnchanged() {
        AuthorizationService service = service(Set.of("a"));
        when(ops.multiGet(anyList())).thenReturn(Arrays.asList(null, "5"));
        when(ops.get(RedisKeys.authVersion(2L))).thenReturn("5");

        service.get(9L, 2L);
        service.get(9L, 2L);

        assertThat(loads.get()).isEqualTo(1);
    }

    @Test
    void versionBumpByAnotherServiceInvalidatesLocalCacheImmediately() {
        AuthorizationService service = service(Set.of("a"));
        when(ops.multiGet(anyList())).thenReturn(Arrays.asList(null, "5"), Arrays.asList(null, "6"));
        when(ops.get(RedisKeys.authVersion(2L))).thenReturn("6");

        AuthorizationDto first = service.get(9L, 2L);
        AuthorizationDto second = service.get(9L, 2L);

        assertThat(first.version()).isEqualTo(5);
        assertThat(second.version()).isEqualTo(6);
        assertThat(loads.get()).isEqualTo(2);
    }

    @Test
    void redisOutageFallsBackToLoaderWithoutFailing() {
        AuthorizationService service = service(Set.of("a"));
        doThrow(new RuntimeException("redis down")).when(ops).multiGet(anyList());
        doThrow(new RuntimeException("redis down")).when(ops).get(anyString());

        assertThat(service.get(9L, 2L).has("a")).isTrue();
        // 本地命中且无法核对版本时沿用本地快照，不再打到加载器
        assertThat(service.get(9L, 2L).has("a")).isTrue();
        assertThat(loads.get()).isEqualTo(1);
    }

    @Test
    void snapshotFromAnotherTenantIsRejected() {
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.multiGet(anyList())).thenReturn(Arrays.asList(null, "1"));
        AuthorizationService service = new AuthorizationService(redis, new ObjectMapper(), userId ->
                new AuthorizationDto(userId, 3L, null, false, List.of(), Set.of(), "SELF", false,
                        List.of(), List.of(), List.of(), 2, 0));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.get(9L, 2L))
                .hasMessageContaining("不一致");
    }

    @Test
    void permissionChangesInsideATransactionInvalidateAgainAfterCommit() {
        AuthorizationService service = service(Set.of("a"));
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            service.bumpTenant(2L);
            service.evictUser(9L);
            // 事务中：各失效一次
            org.mockito.Mockito.verify(ops, org.mockito.Mockito.times(1)).increment(RedisKeys.authVersion(2L));
            org.mockito.Mockito.verify(redis, org.mockito.Mockito.times(1)).delete(RedisKeys.authz(9L));
            // 提交后：再各失效一次，覆盖"提交前读到旧权限、带着新版本号写进缓存"的窗口
            org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations()
                    .forEach(org.springframework.transaction.support.TransactionSynchronization::afterCommit);
            org.mockito.Mockito.verify(ops, org.mockito.Mockito.times(2)).increment(RedisKeys.authVersion(2L));
            org.mockito.Mockito.verify(redis, org.mockito.Mockito.times(2)).delete(RedisKeys.authz(9L));
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
        }
    }
}
