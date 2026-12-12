package com.zhiwei.agent.common.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 请求频率限流的阈值，对应 agent.rate-limit.*，放在 Nacos 配置中心按环境调整。
 * <p>
 * 支持热更新：Nacos 里改完发布，Spring Cloud 会重新绑定这个 Bean，限流器每次请求都读当前值，不用重启。
 * 默认值就是改造前写死在代码里的数值，没有配置时行为不变。
 * <p>
 * 每个桶的含义：容量 = 允许的突发请求数；每秒补充 = 长期平均允许的速率。
 */
@Data
@ConfigurationProperties(prefix = "agent.rate-limit")
public class RateLimitProperties {

    /** 网关：普通接口，按客户端 IP。挡住脚本刷接口。 */
    private Bucket gatewayIp = new Bucket(120, 20);
    /** 网关：流式对话接口，按客户端 IP（约 5 秒回一个令牌）。一次回答占用模型几十秒，必须单独收紧。 */
    private Bucket gatewayChat = new Bucket(6, 0.2);
    /** 对话服务：按用户的提问频率（每 10 秒补 1 个）。多实例共享 Redis 计数。 */
    private Bucket chatUser = new Bucket(6, 0.1);
    /** 账号服务：按"租户 + 用户名"的登录频率，防单账号爆破；IP 维度由网关负责。 */
    private Bucket login = new Bucket(10, 0.1);

    /** 一个令牌桶的参数。 */
    @Data
    public static class Bucket {

        /** 容量：允许的突发请求数，必须大于 0。 */
        private double capacity;
        /** 每秒补充的令牌数，必须大于 0。 */
        private double refillPerSecond;

        public Bucket() {
        }

        public Bucket(double capacity, double refillPerSecond) {
            this.capacity = capacity;
            this.refillPerSecond = refillPerSecond;
        }

        public void setCapacity(double capacity) {
            if (capacity <= 0) {
                throw new IllegalArgumentException("agent.rate-limit 的 capacity 必须大于 0，实际为 " + capacity);
            }
            this.capacity = capacity;
        }

        public void setRefillPerSecond(double refillPerSecond) {
            if (refillPerSecond <= 0) {
                throw new IllegalArgumentException("agent.rate-limit 的 refill-per-second 必须大于 0，实际为 " + refillPerSecond);
            }
            this.refillPerSecond = refillPerSecond;
        }
    }
}
