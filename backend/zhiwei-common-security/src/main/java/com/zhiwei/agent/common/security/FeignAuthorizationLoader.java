package com.zhiwei.agent.common.security;

import com.zhiwei.agent.api.dto.AuthorizationDto;
import com.zhiwei.agent.api.feign.UserInternalClient;
import com.zhiwei.agent.api.support.Results;

/** 经 Feign 从账号服务获取授权快照。账号服务熔断时抛 BizException（权限校验失败关闭，不会放行）。 */
public class FeignAuthorizationLoader implements AuthorizationLoader {

    private final UserInternalClient userClient;

    public FeignAuthorizationLoader(UserInternalClient userClient) {
        this.userClient = userClient;
    }

    @Override
    public AuthorizationDto load(Long userId) {
        return Results.call(() -> userClient.authorization(userId));
    }
}
