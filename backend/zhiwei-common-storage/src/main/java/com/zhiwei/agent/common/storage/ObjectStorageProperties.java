package com.zhiwei.agent.common.storage;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 对象存储配置，前缀 {@code agent.storage}。
 * <p>
 * 兼容任何 S3 协议实现：MinIO（本地 docker-compose 默认）、阿里云 OSS、腾讯云 COS、AWS S3。
 * 切换到云厂商时只改配置，代码不用动——这也是当初把存储抽成模块的原因。
 */
@Data
@ConfigurationProperties(prefix = "agent.storage")
public class ObjectStorageProperties {

    /** 是否启用对象存储；false 时退回本地磁盘（仅保留给极端降级场景，正常都应开启）。 */
    private boolean enabled = true;

    /** S3 端点（服务端访问用），例如 {@code http://127.0.0.1:9020}（docker-compose 把 MinIO 的 9000 映射到 9020）。 */
    private String endpoint = "http://127.0.0.1:9020";

    /**
     * 浏览器访问 MinIO 的地址，用于生成预签名 URL；为空时与 {@code endpoint} 相同。
     * <p>
     * 容器部署时服务端用内网地址（如 {@code http://minio:9000}），浏览器解析不了这个主机名；
     * 而签名里包含主机名，事后替换 URL 的主机会导致签名失效，所以必须直接用对外地址签名。
     */
    private String publicEndpoint = "";

    /** 云厂商 region；MinIO 不校验，但 SDK 要求非空。 */
    private String region = "us-east-1";

    /** 访问密钥。 */
    private String accessKey = "zhiwei";

    /** 密钥。 */
    private String secretKey = "zhiwei123456";

    /**
     * 单桶模式：所有对象放在一个 bucket 里，知识库 / 用户通过对象前缀隔离。
     * 多桶会让"列举某用户的文件""统一设置生命周期"这类运维动作变复杂，单桶 + 前缀是 S3 的主流做法。
     */
    private String bucket = "zhiwei";

    /**
     * 桶内对象前缀，用于与其他系统共享同一个桶时隔离。
     * 空串表示直接用桶根目录；本项目的正式对象键都以 {@code uploads/}、{@code extracted/}、{@code exports/} 开头。
     */
    private String prefix = "";

    /** 预签名下载 URL 的有效期（分钟）。前端拿 URL 直接下载，避免文件流经 Java 服务。 */
    private int presignMinutes = 10;

    /** 单文件大小上限（字节），默认 20MB；与 servlet multipart 的限制保持一致。 */
    private long maxBytes = 20L * 1024 * 1024;
}
