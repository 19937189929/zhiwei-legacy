package com.zhiwei.agent.common.storage;

import io.minio.MinioClient;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * 对象存储自动装配。配置 {@code agent.storage.enabled=true}（默认）时生效。
 * <p>
 * 只创建一个 MinioClient：它是线程安全的，内部基于 OkHttp 连接池，全进程共用一个实例即可。
 */
@AutoConfiguration
@ConditionalOnClass(MinioClient.class)
@ConditionalOnProperty(prefix = "agent.storage", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(ObjectStorageProperties.class)
public class ObjectStorageAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public MinioClient minioClient(ObjectStorageProperties properties) {
        return MinioClient.builder()
                .endpoint(properties.getEndpoint())
                .credentials(properties.getAccessKey(), properties.getSecretKey())
                .region(properties.getRegion())
                .build();
    }

    /**
     * 对象存储门面。Bean 初始化完成时会确保 bucket 存在，
     * 所以注入它的服务启动日志里能看到 "object storage ready"。
     */
    @Bean
    @ConditionalOnMissingBean
    public ObjectStorage objectStorage(MinioClient minioClient, ObjectStorageProperties properties) {
        ObjectStorage storage = new ObjectStorage(minioClient, presigner(minioClient, properties), properties);
        storage.ensureBucket();
        return storage;
    }

    /**
     * 预签名用的客户端。配置了 public-endpoint 时单独建一个：预签名是纯本地计算（已指定 region，不会去探测），
     * 这个客户端不会真正连接对外地址，所以服务端访问不到对外地址也没关系。不注册成 Bean，避免和 minioClient 冲突。
     */
    private static MinioClient presigner(MinioClient internal, ObjectStorageProperties properties) {
        String publicEndpoint = properties.getPublicEndpoint();
        if (publicEndpoint == null || publicEndpoint.isBlank() || publicEndpoint.equals(properties.getEndpoint())) {
            return internal;
        }
        return MinioClient.builder()
                .endpoint(publicEndpoint)
                .credentials(properties.getAccessKey(), properties.getSecretKey())
                .region(properties.getRegion())
                .build();
    }
}
