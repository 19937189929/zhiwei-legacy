package com.zhiwei.agent.common.security;

import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronization;
import tools.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.common.context.UserContext;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.common.redis.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * 授权快照的读取、缓存与失效。
 * <p>
 * 三级缓存：
 * <ol>
 *   <li>请求级：同一个请求里多次判断权限只取一次（RequestAttributes）；</li>
 *   <li>本地 Caffeine 3 秒：命中时只核对一次租户版本号（GET 一个计数 key），省掉快照 JSON 的读取与反序列化；</li>
 *   <li>Redis 30 分钟 + 租户版本号：本地未命中时 {@code MGET authz:{userId} ver:{tenantId}} 一次往返，
 *       快照里记录的版本号与当前版本不一致就重新加载——权限变更只需要 INCR 一次版本号，
 *       该租户所有用户的快照在所有服务、所有实例上立即失效，不需要逐个删 key，也不需要用户重新登录。</li>
 * </ol>
 * Redis 不可用时降级为每次直接加载（经 Feign 或本地查库），功能不受影响，只是慢一点。
 */
public class AuthorizationService {

    private static final Logger log = LoggerFactory.getLogger(AuthorizationService.class);
    private static final String REQUEST_ATTR = AuthorizationService.class.getName() + ".CURRENT";
    private static final Duration REDIS_TTL = Duration.ofMinutes(30);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final AuthorizationLoader loader;
    private final Cache<Long, AuthorizationDto> local = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofSeconds(3))
            .maximumSize(10_000)
            .build();

    public AuthorizationService(StringRedisTemplate redis, ObjectMapper objectMapper, AuthorizationLoader loader) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.loader = loader;
    }

    // ------------------------------------------------------------------ 读取

    /** 当前登录用户的授权快照。 */
    public AuthorizationDto current() {
        LoginUser user = UserContext.require();
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs != null && attrs.getAttribute(REQUEST_ATTR, RequestAttributes.SCOPE_REQUEST)
                instanceof AuthorizationDto memo && memo.userId().equals(user.id())) {
            return memo;
        }
        AuthorizationDto dto = get(user.id(), user.tenantId());
        if (attrs != null) {
            attrs.setAttribute(REQUEST_ATTR, dto, RequestAttributes.SCOPE_REQUEST);
        }
        return dto;
    }

    /**
     * 指定用户的授权快照。
     *
     * @throws BizException 用户不存在、已停用（401），或快照租户与令牌租户不一致（401）
     */
    public AuthorizationDto get(Long userId, Long tenantId) {
        String authzKey = RedisKeys.authz(userId);
        String versionKey = RedisKeys.authVersion(tenantId);
        AuthorizationDto hit = local.getIfPresent(userId);
        if (hit != null && Objects.equals(hit.tenantId(), tenantId)) {
            // 本地命中也要核对一次版本号：权限变更是在账号服务里 INCR 的，本实例的 Caffeine 感知不到，
            // 不核对的话最多会有 3 秒仍按旧权限放行。只读一个很小的计数 key，省掉的是快照 JSON 的读取与反序列化
            String current = readVersion(versionKey);
            if (current == null || hit.version() == parseLong(current)) {
                return hit;
            }
            local.invalidate(userId);
        }
        List<String> values = null;
        try {
            values = redis.opsForValue().multiGet(Arrays.asList(authzKey, versionKey));
        } catch (RuntimeException e) {
            log.warn("authorization cache unavailable, loading directly: {}", e.getMessage());
        }
        // 先读版本号再加载：加载期间如果又有权限变更，快照会带着旧版本号写入，下次读取时自然失效
        long version = values == null ? 0L : parseLong(values.get(1));
        if (values != null && values.get(0) != null) {
            AuthorizationDto cached = parse(values.get(0));
            if (cached != null && cached.version() == version && Objects.equals(cached.tenantId(), tenantId)) {
                local.put(userId, cached);
                return cached;
            }
        }
        AuthorizationDto loaded = loader.load(userId);
        if (loaded == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "账号不存在或已停用");
        }
        if (!Objects.equals(loaded.tenantId(), tenantId)) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "登录信息与所属企业不一致，请重新登录");
        }
        AuthorizationDto stamped = loaded.withVersion(version);
        if (values != null) {
            try {
                redis.opsForValue().set(authzKey, objectMapper.writeValueAsString(stamped), REDIS_TTL);
            } catch (Exception e) {
                log.warn("failed to cache authorization of {}: {}", userId, e.getMessage());
            }
        }
        local.put(userId, stamped);
        return stamped;
    }

    // ------------------------------------------------------------------ 判断

    /** 当前用户是否拥有权限码。 */
    public boolean has(String permission) {
        return current().has(permission);
    }

    /** 要求当前用户拥有权限码，否则 403。 */
    public void require(String permission) {
        if (!has(permission)) {
            throw new BizException(ErrorCode.FORBIDDEN, "缺少权限：" + permission);
        }
    }

    /** 当前用户的数据范围过滤条件。 */
    public DataScopeFilter dataScope() {
        AuthorizationDto dto = current();
        if (dto.superAdmin() || dto.allData()) {
            return DataScopeFilter.unrestricted();
        }
        return DataScopeFilter.of(dto.userId(), dto.scopeDeptIds());
    }

    // ------------------------------------------------------------------ 失效

    /** 租户权限版本号 +1：该租户所有用户的快照随即失效。 */
    public void bumpTenant(Long tenantId) {
        doBumpTenant(tenantId);
        // 权限变更都在事务里：提交前的这段时间，并发请求会从数据库读到旧权限、却带着新版本号写进缓存，
        // 收回的权限会一直有效到缓存过期。所以提交后再递增一次（同缓存的延迟双删）
        afterCommit(() -> doBumpTenant(tenantId));
    }

    private void doBumpTenant(Long tenantId) {
        try {
            redis.opsForValue().increment(RedisKeys.authVersion(tenantId));
        } catch (RuntimeException e) {
            log.warn("failed to bump authorization version of tenant {}: {}", tenantId, e.getMessage());
        }
        local.invalidateAll();
    }

    /** 只让某个用户的快照失效（例如只改了他的角色或部门）。 */
    public void evictUser(Long userId) {
        doEvictUser(userId);
        afterCommit(() -> doEvictUser(userId));
    }

    private void doEvictUser(Long userId) {
        try {
            redis.delete(RedisKeys.authz(userId));
        } catch (RuntimeException e) {
            log.warn("failed to evict authorization of {}: {}", userId, e.getMessage());
        }
        local.invalidate(userId);
    }

    /** 有事务时注册提交后回调，没有事务时不需要第二次（第一次就是最终状态）。 */
    private static void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        }
    }

    /** 读租户权限版本号；Redis 不可用时返回 null（调用方按"无法核对、沿用本地快照"降级）。没有 key 视为版本 0。 */
    private String readVersion(String versionKey) {
        try {
            String value = redis.opsForValue().get(versionKey);
            return value == null ? "0" : value;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private AuthorizationDto parse(String json) {
        try {
            return objectMapper.readValue(json, AuthorizationDto.class);
        } catch (Exception e) {
            return null;
        }
    }

    private static long parseLong(String value) {
        if (value == null) {
            return 0L;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
