package com.zhiwei.agent.user.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.common.util.Ids;
import com.zhiwei.agent.user.dto.ApiTokenDtos.Created;
import com.zhiwei.agent.user.dto.ApiTokenDtos.CreateRequest;
import com.zhiwei.agent.user.dto.ApiTokenDtos.View;
import com.zhiwei.agent.user.entity.ApiToken;
import com.zhiwei.agent.user.entity.SysTenant;
import com.zhiwei.agent.user.entity.SysUser;
import com.zhiwei.agent.user.mapper.ApiTokenMapper;
import com.zhiwei.agent.user.support.Hashes;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;

/**
 * 个人访问令牌：MCP 客户端（Claude Desktop、Cursor 等）接入知识库工具时使用。
 * <p>
 * 为什么不直接用登录的 JWT：访问令牌 30 分钟过期，刷新令牌在 HttpOnly Cookie 里且每次轮换，
 * 都不适合写进 MCP 客户端的配置文件长期使用。个人访问令牌是一串高熵随机数，库里只存摘要，
 * 每次调用都经 {@link #verify(String)} 重新检查账号与企业状态，所以"长期有效"不等于"失控"：
 * 账号被停用、企业到期，令牌立即失效；改密、被停用、被重置密码时由 {@link TokenRevoker} 随刷新令牌一起吊销。
 */
@Service
public class ApiTokenService {

    /** 令牌前缀：泄露到代码仓库时容易被密钥扫描工具识别，也方便用户认出这是知微的令牌。 */
    static final String PREFIX = "zw_pat_";
    /** 每个用户最多保留的有效令牌数，防止无限创建。 */
    static final int MAX_ACTIVE = 10;
    /** 使用时间的写库间隔：每次 MCP 调用都写一次库没有必要，一分钟内只写一次。 */
    private static final Duration TOUCH_INTERVAL = Duration.ofMinutes(1);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final ApiTokenMapper mapper;
    private final UserService userService;
    private final TenantService tenantService;

    public ApiTokenService(ApiTokenMapper mapper, UserService userService, TenantService tenantService) {
        this.mapper = mapper;
        this.userService = userService;
        this.tenantService = tenantService;
    }

    /** 当前用户的有效令牌，按创建时间倒序。 */
    public List<View> list(Long userId) {
        return mapper.selectList(Wrappers.<ApiToken>lambdaQuery()
                        .eq(ApiToken::getUserId, userId)
                        .eq(ApiToken::getRevoked, 0)
                        .orderByDesc(ApiToken::getCreatedAt))
                .stream().map(ApiTokenService::toView).toList();
    }

    /**
     * 创建令牌，原文只在返回值里出现这一次。
     *
     * @throws BizException 有效令牌已达上限（409）
     */
    public Created create(Long userId, CreateRequest request) {
        SysUser user = userService.requireEnabled(userId);
        long active = mapper.selectCount(Wrappers.<ApiToken>lambdaQuery()
                .eq(ApiToken::getUserId, userId)
                .eq(ApiToken::getRevoked, 0));
        if (active >= MAX_ACTIVE) {
            throw new BizException(ErrorCode.CONFLICT, "最多保留 " + MAX_ACTIVE + " 个令牌，请先删除不用的");
        }
        // 32 字节随机数（256 位熵），与刷新令牌同一强度
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        LocalDateTime now = LocalDateTime.now();

        ApiToken record = new ApiToken();
        record.setTenantId(user.getTenantId());
        record.setUserId(userId);
        record.setName(request.name().strip());
        record.setTokenPrefix(token.substring(0, PREFIX.length() + 4));
        record.setTokenHash(Hashes.sha256Hex(token));
        record.setExpiresAt(request.expiresInDays() == null ? null : now.plusDays(request.expiresInDays()));
        record.setRevoked(0);
        record.setCreatedAt(now);
        mapper.insert(record);
        return new Created(token, toView(record));
    }

    /** 删除（吊销）自己的一个令牌。只按"ID + 所属用户"更新，别人的令牌 ID 传进来影响 0 行。 */
    public void revoke(Long userId, String tokenId) {
        int changed = mapper.update(null, Wrappers.<ApiToken>lambdaUpdate()
                .set(ApiToken::getRevoked, 1)
                .eq(ApiToken::getId, Ids.parse(tokenId, "tokenId"))
                .eq(ApiToken::getUserId, userId)
                .eq(ApiToken::getRevoked, 0));
        if (changed == 0) {
            throw BizException.notFound("令牌不存在或已删除");
        }
    }

    /**
     * 校验令牌并返回它代表的身份。调用方：AI 服务的 MCP 端点，每次工具调用前调用一次（AI 服务侧有短时缓存）。
     * <p>
     * 失败一律返回同一个 401，不区分"不存在 / 已吊销 / 已过期"，避免被用来探测令牌是否存在；
     * 账号停用、企业停用 / 到期沿用登录时的错误码，让用户知道该找管理员。
     */
    public Identity verify(String token) {
        if (token == null || !token.startsWith(PREFIX)) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "访问令牌无效");
        }
        ApiToken record = mapper.selectOne(Wrappers.<ApiToken>lambdaQuery()
                .eq(ApiToken::getTokenHash, Hashes.sha256Hex(token)));
        LocalDateTime now = LocalDateTime.now();
        if (record == null || record.getRevoked() != 0
                || (record.getExpiresAt() != null && !record.getExpiresAt().isAfter(now))) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "访问令牌无效");
        }
        SysUser user = userService.requireEnabled(record.getUserId());
        SysTenant tenant = tenantService.requireActive(user.getTenantId());
        touch(record, now);
        String name = user.getNickname() == null ? user.getUsername() : user.getNickname();
        return new Identity(Ids.str(user.getId()), Ids.str(tenant.getId()), user.getUsername(), name);
    }

    /** 更新最近使用时间：只在距上次超过一分钟时写库，条件更新保证并发调用只写一次。 */
    private void touch(ApiToken record, LocalDateTime now) {
        LocalDateTime last = record.getLastUsedAt();
        if (last != null && last.plus(TOUCH_INTERVAL).isAfter(now)) {
            return;
        }
        mapper.update(null, Wrappers.<ApiToken>lambdaUpdate()
                .set(ApiToken::getLastUsedAt, now)
                .eq(ApiToken::getId, record.getId())
                .and(w -> w.isNull(ApiToken::getLastUsedAt).or().lt(ApiToken::getLastUsedAt, now.minus(TOUCH_INTERVAL))));
    }

    private static View toView(ApiToken token) {
        return new View(Ids.str(token.getId()), token.getName(), token.getTokenPrefix(), token.getExpiresAt(),
                token.getLastUsedAt(), token.getCreatedAt());
    }

    /**
     * 令牌代表的身份，AI 服务据此设置回调 Java 时的 X-User-Id / X-Tenant-Id。
     *
     * @param userId      用户 ID
     * @param tenantId    租户 ID
     * @param username    登录名
     * @param displayName 展示名（优先昵称）
     */
    public record Identity(String userId, String tenantId, String username, String displayName) {
    }
}
