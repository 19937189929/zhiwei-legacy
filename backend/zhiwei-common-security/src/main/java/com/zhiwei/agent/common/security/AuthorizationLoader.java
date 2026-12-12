package com.zhiwei.agent.common.security;

import com.zhiwei.agent.api.dto.AuthorizationDto;

/**
 * 加载用户授权快照的来源。
 * <p>
 * 默认实现 {@link FeignAuthorizationLoader} 经 Feign 调账号服务；账号服务自己提供直接查库的实现覆盖默认实现。
 * 返回值的 version 字段会被 {@link AuthorizationService} 覆盖为读取前的租户版本号。
 */
public interface AuthorizationLoader {

    /**
     * @param userId 用户 ID
     * @return 授权快照；用户不存在或已停用时返回 null
     */
    AuthorizationDto load(Long userId);
}
