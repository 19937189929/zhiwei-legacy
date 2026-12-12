package com.zhiwei.agent.user.support;

import com.zhiwei.agent.api.dto.UserQuotaDto;
import com.zhiwei.agent.api.dto.UserSummaryDto;
import com.zhiwei.agent.user.dto.UserProfile;
import com.zhiwei.agent.user.entity.SysUser;

/**
 * 账号实体到对外视图的转换。集中在一处，避免 Controller 里散落映射代码。
 */
public final class UserViews {

    private UserViews() {
    }

    /** 转成用户自己可见的资料。不包含密码摘要；status 为空时按正常处理。 */
    public static UserProfile toProfile(SysUser user) {
        return toProfile(user, null);
    }

    /** 带租户名称的个人资料（登录响应、个人中心使用）。 */
    public static UserProfile toProfile(SysUser user, String tenantName) {
        return new UserProfile(
                String.valueOf(user.getId()),
                user.getUsername(),
                user.getNickname(),
                user.getEmail(),
                user.getAvatar(),
                user.getRole(),
                user.getTenantId() == null ? null : String.valueOf(user.getTenantId()),
                tenantName,
                user.getDeptId() == null ? null : String.valueOf(user.getDeptId()),
                user.getStatus() == null ? 1 : user.getStatus(),
                user.getCreatedAt());
    }

    /**
     * 转成运营后台的用户概要，附带额度信息；没有额度记录时上限为 null（不限）、已用为 0。
     * 额度传入的是 QuotaService 换算过的快照，已用量是本月口径，跨月后自动显示为 0。
     */
    public static UserSummaryDto toSummary(SysUser user, UserQuotaDto quota) {
        return new UserSummaryDto(
                String.valueOf(user.getId()),
                user.getUsername(),
                user.getNickname(),
                user.getEmail(),
                user.getRole(),
                user.getStatus() == null ? 1 : user.getStatus(),
                quota == null ? null : quota.monthlyLimit(),
                quota == null ? 0 : quota.usedTokens(),
                user.getLastLoginAt(),
                user.getCreatedAt());
    }
}
