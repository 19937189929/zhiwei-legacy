package com.zhiwei.agent.user.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.api.dto.UserStatsDto;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.user.dto.ChangePasswordRequest;
import com.zhiwei.agent.user.dto.UpdateProfileRequest;
import com.zhiwei.agent.user.dto.UserProfile;
import com.zhiwei.agent.user.entity.SysTenant;
import com.zhiwei.agent.user.entity.SysUser;
import com.zhiwei.agent.user.mapper.SysTenantMapper;
import com.zhiwei.agent.user.mapper.SysUserMapper;
import com.zhiwei.agent.user.support.UserViews;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;

/**
 * 账号资料（个人中心）与账号域统计。
 * 企业成员管理（新增、编辑、分配角色、调额度）在 {@link SystemUserService}，受功能权限与数据权限约束。
 */
@Service
public class UserService {

    private final SysUserMapper userMapper;
    private final SysTenantMapper tenantMapper;
    private final DirectoryEvents directoryEvents;
    private final TokenRevoker tokenRevoker;
    private final PasswordEncoder passwordEncoder;

    public UserService(SysUserMapper userMapper, SysTenantMapper tenantMapper, DirectoryEvents directoryEvents,
                       TokenRevoker tokenRevoker, PasswordEncoder passwordEncoder) {
        this.directoryEvents = directoryEvents;
        this.userMapper = userMapper;
        this.tenantMapper = tenantMapper;
        this.tokenRevoker = tokenRevoker;
        this.passwordEncoder = passwordEncoder;
    }

    /** 按 ID 查账号，不存在（含已逻辑删除）时抛 404。不校验状态，停用账号也能查到。 */
    public SysUser requireUser(Long userId) {
        SysUser user = userMapper.selectById(userId);
        if (user == null) {
            throw BizException.notFound("用户不存在");
        }
        return user;
    }

    /** 当前用户资料。 */
    public UserProfile profile(Long userId) {
        SysUser user = requireUser(userId);
        SysTenant tenant = tenantMapper.selectById(user.getTenantId());
        return UserViews.toProfile(user, tenant == null ? null : tenant.getName());
    }

    /**
     * 修改个人资料，只更新请求中出现的字段。
     * 昵称不能改成空串（为空则忽略）；邮箱、头像传空串表示清空，传 null 表示不修改。
     */
    @Transactional(rollbackFor = Exception.class)
    public UserProfile updateProfile(Long userId, UpdateProfileRequest request) {
        SysUser user = requireUser(userId);
        boolean renamed = false;
        if (StringUtils.hasText(request.nickname()) && !request.nickname().strip().equals(user.getNickname())) {
            user.setNickname(request.nickname().strip());
            renamed = true;
        }
        if (request.email() != null) {
            user.setEmail(request.email().strip());
        }
        if (request.avatar() != null) {
            user.setAvatar(request.avatar().strip());
        }
        // 只更新资料列，不把读到的密码哈希、状态写回去（并发停用 / 改密不会被覆盖）
        userMapper.update(null, Wrappers.<SysUser>lambdaUpdate()
                .set(SysUser::getNickname, user.getNickname())
                .set(SysUser::getEmail, user.getEmail())
                .set(SysUser::getAvatar, user.getAvatar())
                .eq(SysUser::getId, userId));
        if (renamed) {
            directoryEvents.userRenamed(user);
        }
        return profile(userId);
    }

    /**
     * 改密后吊销所有刷新令牌并写入访问令牌吊销点：旧设备无法再续期，必须重新登录。
     * 访问令牌在网关侧也会按吊销点被拒绝，不再有最长 30 分钟的残留窗口。
     */
    @Transactional(rollbackFor = Exception.class)
    public void changePassword(Long userId, ChangePasswordRequest request) {
        SysUser user = requireUser(userId);
        if (!passwordEncoder.matches(request.oldPassword(), user.getPasswordHash())) {
            throw BizException.badRequest("原密码不正确");
        }
        // BCrypt 每次加盐结果不同，不能比较两个摘要，只能用 matches 判断新密码是否与旧密码相同
        if (passwordEncoder.matches(request.newPassword(), user.getPasswordHash())) {
            throw BizException.badRequest("新密码不能与原密码相同");
        }
        // 以读到的旧哈希做 CAS：两个设备同时改密时只有一个成功，也不会把并发停用写回启用
        int changed = userMapper.update(null, Wrappers.<SysUser>lambdaUpdate()
                .set(SysUser::getPasswordHash, passwordEncoder.encode(request.newPassword()))
                .eq(SysUser::getId, userId)
                .eq(SysUser::getPasswordHash, user.getPasswordHash()));
        if (changed == 0) {
            throw BizException.badRequest("密码刚刚被修改过，请重新登录后再试");
        }
        tokenRevoker.revokeAll(userId);
    }

    /**
     * 运营看板的用户统计：总数、近 7 天新注册、近 30 天有登录。
     * 三个统计都只返回聚合值，走 created_at / last_login_at 索引。
     */
    public UserStatsDto stats() {
        LocalDateTime now = LocalDateTime.now();
        // 三个都是单表计数，租户条件由拦截器追加（运营看板只统计本企业）
        long total = userMapper.selectCount(null);
        long newUsers = userMapper.selectCount(Wrappers.<SysUser>lambdaQuery()
                .ge(SysUser::getCreatedAt, now.minusDays(7)));
        long activeUsers = userMapper.selectCount(Wrappers.<SysUser>lambdaQuery()
                .ge(SysUser::getLastLoginAt, now.minusDays(30)));
        return new UserStatsDto(total, newUsers, activeUsers);
    }

    /** 查账号并要求状态正常，刷新令牌时使用。 */
    public SysUser requireEnabled(Long userId) {
        SysUser user = requireUser(userId);
        if (user.getStatus() == null || user.getStatus() == 0) {
            throw new BizException(ErrorCode.FORBIDDEN, "账号已停用，请联系管理员");
        }
        return user;
    }
}
