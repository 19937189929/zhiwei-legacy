package com.zhiwei.agent.common.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 内部接口调用凭据。
 * <p>
 * 业务服务之间的 /internal/** 接口不经过网关，必须靠共享密钥挡住公网误访问。
 * 生产环境应从 Nacos 加密配置注入，并定期轮换。
 * <p>
 * 服务端由 InternalAuthFilter 读取它校验请求头；调用端（Feign 的 InternalFeignConfig、ai-service）
 * 必须配置相同的 agent.internal.token。
 */
@Data
@ConfigurationProperties(prefix = "agent.internal")
public class InternalProperties {

    /** 是否校验内部令牌，对应 agent.internal.enabled；只应在本地联调时关闭。 */
    private boolean enabled = true;
    /** 共享密钥，对应 agent.internal.token，通过 X-Internal-Token 请求头传递；默认值仅用于本地开发。 */
    private String token = "zhiwei-internal-dev-token";
}
