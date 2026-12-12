package com.zhiwei.agent.gateway.filter;

import com.zhiwei.agent.common.constant.HeaderNames;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.common.jwt.JwtTokenService;
import com.zhiwei.agent.common.jwt.LoginUser;
import com.zhiwei.agent.gateway.support.GatewayResponses;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 统一鉴权过滤器，所有经网关进入的请求都会经过这里。
 * <p>
 * 关键点：
 * 1. 先删除外部传入的 X-User-* / X-Tenant-Id / X-Internal-Token，再写入可信值，防止越权伪造；
 * 2. /internal/** 一律拒绝，内部接口只能服务间直连；
 * 3. 租户停用 / 到期后，该租户所有令牌立即失效（403 TENANT_DISABLED）；
 * 4. 白名单只包含登录、注册、刷新令牌、退出登录与健康检查。
 * <p>
 * 网关<b>不做</b>菜单 / 按钮级别的权限判断：权限码随角色配置随时变化，放在网关需要同步整套授权数据；
 * 功能权限由各服务的 @RequirePermission 基于授权快照校验，数据权限由各服务的 SQL 条件实现。
 * <p>
 * 依赖：{@link JwtTokenService} 本地验签，不查库；为了让"改密 / 停用 / 角色变更"立即生效，
 * 额外查一次 Redis 里的吊销时间点：签发时间不晚于吊销时间的令牌一律拒绝。
 * 这是无状态 JWT 与"立即失效"之间最常见的折中——只在认证链路多一次 Redis 读，不查 MySQL。
 * 下游服务通过 common-web 的 UserContextInterceptor 读取这里写入的身份头。
 * <p>
 * 执行顺序：RequestId(HIGHEST) → RateLimit(+10) → Auth(+20)。限流放在鉴权之前，
 * 未登录的刷接口流量在验签前就被挡掉，节省 JWT 解析开销。
 */
@Component
public class AuthGlobalFilter implements GlobalFilter, Ordered {

    /**
     * 免登录路径前缀，按 startsWith 匹配。
     * logout 放行是因为它只依赖 HttpOnly 刷新令牌 Cookie，accessToken 过期后用户仍需要能正常退出。
     */
    /**
     * 吊销时间点 key 前缀。与 {@code RedisKeys.revokedBefore} 保持一致；
     * 网关不依赖 common-redis（阻塞式 Redis 客户端不适合 WebFlux 线程），所以直接写常量。
     */
    private static final String REVOKED_BEFORE_PREFIX = "zw:auth:revoked:";
    /** 租户停用标记 key 前缀，与 {@code RedisKeys.tenantDisabled} 保持一致。 */
    private static final String TENANT_DISABLED_PREFIX = "zw:tenant:disabled:";

    private static final List<String> PUBLIC_PREFIXES = List.of(
            "/api/auth/login",
            "/api/auth/register",
            "/api/auth/refresh",
            "/api/auth/logout",
            "/actuator/health"
    );

    private final JwtTokenService jwtTokenService;
    private final GatewayResponses responses;
    /** 吊销时间点查询。Redis 不可用时放行，吊销属于"更严格"的检查，不能让它变成登录故障。 */
    private final ReactiveStringRedisTemplate redis;

    public AuthGlobalFilter(JwtTokenService jwtTokenService, GatewayResponses responses,
                            ReactiveStringRedisTemplate redis) {
        this.jwtTokenService = jwtTokenService;
        this.responses = responses;
        this.redis = redis;
    }

    /**
     * 鉴权主流程。
     * <p>
     * 失败时直接写出统一 JSON 错误并终止链路：未带或无效令牌返回 401（{@link ErrorCode#UNAUTHORIZED}），
     * 访问 /internal/** 返回 403（{@link ErrorCode#FORBIDDEN}），租户停用返回 403（{@link ErrorCode#TENANT_DISABLED}）。
     * 成功时把可信身份写入请求头后转发到下游服务。
     */
    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        String path = request.getURI().getPath();

        // CORS 预检请求不带 Authorization，拦下会导致浏览器跨域失败；交给 globalcors 处理
        if ("OPTIONS".equalsIgnoreCase(request.getMethod().name())) {
            return chain.filter(exchange);
        }
        if (path.startsWith("/internal/")) {
            return responses.error(exchange.getResponse(), ErrorCode.FORBIDDEN, "内部接口不对外暴露");
        }
        // 白名单同样要清洗请求头：否则攻击者可以在登录请求里伪造 X-User-Id 打到下游
        if (isPublic(path)) {
            return chain.filter(exchange.mutate().request(sanitize(request, null)).build());
        }

        String authorization = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        String token = authorization != null && authorization.startsWith("Bearer ")
                ? authorization.substring(7) : null;
        // 过期与签名非法都返回 empty，统一 401，前端据此触发 /api/auth/refresh
        Optional<JwtTokenService.VerifiedToken> verified = jwtTokenService.parseToken(token);
        if (verified.isEmpty()) {
            return responses.error(exchange.getResponse(), ErrorCode.UNAUTHORIZED);
        }
        LoginUser user = verified.get().user();
        return checkState(user, verified.get().issuedAt())
                .flatMap(state -> switch (state) {
                    case REVOKED -> responses.error(exchange.getResponse(), ErrorCode.TOKEN_REVOKED,
                            "登录状态已失效，请重新登录");
                    case TENANT_DISABLED -> responses.error(exchange.getResponse(), ErrorCode.TENANT_DISABLED);
                    case OK -> chain.filter(exchange.mutate().request(sanitize(request, user)).build());
                });
    }

    /** 令牌状态检查结果。 */
    private enum TokenState { OK, REVOKED, TENANT_DISABLED }

    /**
     * 一次 MGET 同时查"用户令牌吊销时间点"和"租户停用标记"，认证链路只多一次 Redis 往返。
     * Redis 故障时放行（可用性优先，两者都属于"更严格"的检查）。
     */
    private Mono<TokenState> checkState(LoginUser user, Instant issuedAt) {
        return redis.opsForValue()
                .multiGet(List.of(REVOKED_BEFORE_PREFIX + user.id(), TENANT_DISABLED_PREFIX + user.tenantId()))
                .map(values -> {
                    if (values.size() > 1 && values.get(1) != null) {
                        return TokenState.TENANT_DISABLED;
                    }
                    return isRevoked(values.isEmpty() ? null : values.get(0), issuedAt)
                            ? TokenState.REVOKED : TokenState.OK;
                })
                .defaultIfEmpty(TokenState.OK)
                .onErrorResume(e -> Mono.just(TokenState.OK));
    }

    /**
     * 令牌是否已被主动吊销。
     * <p>
     * Redis 中存的是"吊销发生的时间点"（epoch 秒）。令牌签发时间（iat，秒级）不晚于它即视为已吊销。
     * 因为 iat 只有秒级精度，与吊销同一秒签发的令牌也会被拒绝——这个代价换来的是实现简单，
     * 用户重新登录即可恢复，可以接受。
     */
    private static boolean isRevoked(String raw, Instant issuedAt) {
        if (raw == null) {
            return false;
        }
        try {
            return issuedAt.getEpochSecond() <= Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * 清洗身份相关请求头并写入可信值。
     *
     * @param request 原始请求
     * @param user    已验签的登录用户；为 null 表示公开接口，只删除不写入
     * @return 替换了请求头的新请求对象（ServerHttpRequest 不可变，必须 mutate）
     */
    private ServerHttpRequest sanitize(ServerHttpRequest request, LoginUser user) {
        return request.mutate().headers(headers -> {
            // 先删后写：外部传入的同名头一律丢弃，下游只信任网关写入的值
            headers.remove(HeaderNames.USER_ID);
            headers.remove(HeaderNames.USER_ROLE);
            headers.remove(HeaderNames.USER_NAME);
            headers.remove(HeaderNames.TENANT_ID);
            headers.remove(HeaderNames.INTERNAL_TOKEN);
            if (user != null) {
                headers.set(HeaderNames.USER_ID, String.valueOf(user.id()));
                headers.set(HeaderNames.TENANT_ID, String.valueOf(user.tenantId()));
                headers.set(HeaderNames.USER_ROLE, user.role().name());
                // 昵称可能是中文，HTTP 头只保证 ISO-8859-1，必须 URL 编码，下游 decode 还原
                headers.set(HeaderNames.USER_NAME,
                        HeaderNames.encode(user.nickname() == null ? user.username() : user.nickname()));
            }
        }).build();
    }

    private boolean isPublic(String path) {
        return PUBLIC_PREFIXES.stream().anyMatch(path::startsWith);
    }

    /**
     * 排在 RequestId(HIGHEST_PRECEDENCE) 与 RateLimit(+10) 之后，
     * 保证鉴权失败的响应也带 X-Request-Id，且被限流的请求不再做 JWT 验签。
     */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 20;
    }
}
