package com.zhiwei.agent.common.storage;

import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.errors.ErrorResponseException;
import io.minio.http.Method;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * MinIO（S3 协议）对象存储封装。
 * <p>
 * 只暴露业务真正需要的动作：上传、下载、删除、生成预签名 URL、判断存在、读取大小。
 * 业务代码不直接接触 MinioClient，换成 OSS / S3 时只改这一个类。
 * <p>
 * 启动时确保 bucket 存在：本地开发第一次跑不用再手动去控制台建桶；
 * 并发启动多个实例时，创建失败只可能是"已被别人建好"，直接忽略。
 * <p>
 * 异常策略：上传是主链路，失败抛 {@link BizException}；下载时对象不存在抛 404；
 * 删除失败只记日志（数据库记录已经删了，残留对象不影响业务，可由运维按前缀清理）。
 */
public class ObjectStorage {

    private static final Logger log = LoggerFactory.getLogger(ObjectStorage.class);

    private final MinioClient client;
    /** 生成预签名 URL 专用：用浏览器可达的地址签名（见 publicEndpoint）；未单独配置时就是 client。 */
    private final MinioClient presigner;
    private final ObjectStorageProperties properties;

    public ObjectStorage(MinioClient client, ObjectStorageProperties properties) {
        this(client, client, properties);
    }

    public ObjectStorage(MinioClient client, MinioClient presigner, ObjectStorageProperties properties) {
        this.client = client;
        this.presigner = presigner;
        this.properties = properties;
    }

    /** 启动时调用：确保 bucket 存在。失败不阻止应用启动，健康检查会暴露问题。 */
    public void ensureBucket() {
        String bucket = properties.getBucket();
        try {
            boolean exists = client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
            if (!exists) {
                client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
                log.info("object storage bucket '{}' created", bucket);
            } else {
                log.info("object storage ready, bucket={}, endpoint={}", bucket, properties.getEndpoint());
            }
        } catch (Exception e) {
            // 多实例同时启动时，另一个实例可能刚建好桶，这里报错但桶其实存在；只记日志不抛出
            log.warn("ensure bucket '{}' failed: {}", bucket, e.getMessage());
        }
    }

    /**
     * 上传字节数组。
     *
     * @param key     对象键，见 {@link ObjectKeys}
     * @param data    内容
     * @param size    字节数
     * @param contentType MIME 类型，例如 application/pdf；MinIO 会据此在浏览器里决定直接打开还是下载
     * @return 对象键
     */
    public String put(String key, byte[] data, long size, String contentType) {
        return put(key, new ByteArrayInputStream(data), size, contentType);
    }

    /**
     * 流式上传，大文件不会整个读进内存。
     *
     * @param key         对象键
     * @param stream      输入流，调用方负责关闭
     * @param size        字节数；MinIO SDK 要求已知长度（未知长度分片上传需要额外配置）
     * @param contentType MIME 类型
     */
    public String put(String key, InputStream stream, long size, String contentType) {
        try {
            client.putObject(PutObjectArgs.builder()
                    .bucket(properties.getBucket())
                    .object(key)
                    .stream(stream, size, -1)
                    .contentType(contentType == null ? "application/octet-stream" : contentType)
                    .build());
            return key;
        } catch (Exception e) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "文件上传到对象存储失败", e);
        }
    }

    /** 上传 UTF-8 文本（解析全文、CSV）。 */
    public String putText(String key, String text, String contentType) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return put(key, bytes, bytes.length, contentType);
    }

    /**
     * 读取对象为 Resource，用于把文件流直接回给 HTTP 响应。
     *
     * @throws BizException 对象不存在时 404
     */
    public Resource load(String key) {
        try {
            InputStream stream = client.getObject(GetObjectArgs.builder()
                    .bucket(properties.getBucket()).object(key).build());
            return new InputStreamResource(stream);
        } catch (ErrorResponseException e) {
            if ("NoSuchKey".equals(e.errorResponse().code())) {
                throw BizException.notFound("文件不存在");
            }
            throw new BizException(ErrorCode.INTERNAL_ERROR, "文件读取失败", e);
        } catch (Exception e) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "文件读取失败", e);
        }
    }

    /** 读取对象全部内容，用于解析全文（体积受 max-content-chars 限制）。 */
    public String readText(String key) {
        try (InputStream stream = client.getObject(GetObjectArgs.builder()
                .bucket(properties.getBucket()).object(key).build())) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (ErrorResponseException e) {
            if ("NoSuchKey".equals(e.errorResponse().code())) {
                return "";
            }
            throw new BizException(ErrorCode.INTERNAL_ERROR, "文件读取失败", e);
        } catch (Exception e) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "文件读取失败", e);
        }
    }

    /** 删除对象。失败只记日志，不影响已经提交的业务。 */
    public void delete(String key) {
        if (key == null || key.isBlank()) {
            return;
        }
        try {
            client.removeObject(RemoveObjectArgs.builder()
                    .bucket(properties.getBucket()).object(key).build());
        } catch (Exception e) {
            log.warn("delete object {} failed", key, e);
        }
    }

    /**
     * 对象是否存在及其大小。
     *
     * @return 大小（字节）；不存在返回 null。运维排查"数据库有记录、存储没文件"时使用。
     */
    public Long size(String key) {
        try {
            return client.statObject(StatObjectArgs.builder()
                    .bucket(properties.getBucket()).object(key).build()).size();
        } catch (ErrorResponseException e) {
            if ("NoSuchKey".equals(e.errorResponse().code())) {
                return null;
            }
            throw new BizException(ErrorCode.INTERNAL_ERROR, "文件状态查询失败", e);
        } catch (Exception e) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "文件状态查询失败", e);
        }
    }

    /**
     * 生成预签名下载 URL。
     * <p>
     * 前端拿到 URL 后直接向 MinIO 请求，文件流不经过 Java 服务，节省带宽与连接数；
     * URL 带签名与有效期，泄露后最多在有效期内可用。
     *
     * @param key 对象键
     * @return 预签名 URL
     */
    public String presignGet(String key) {
        try {
            return presigner.getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder()
                    .method(Method.GET)
                    .bucket(properties.getBucket())
                    .object(key)
                    .expiry(properties.getPresignMinutes(), TimeUnit.MINUTES)
                    .build());
        } catch (Exception e) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "生成下载地址失败", e);
        }
    }

    /**
     * 生成预签名上传 URL（浏览器直传，不经过 Java）。
     * <p>
     * 注意：直传时 Java 无法校验文件内容与大小，生产环境通常配合"直传回调"再确认大小；
     * 本项目只提供能力，正式上传仍走 Java 中转以执行扩展名 / 大小 / 存储额度校验。
     */
    public String presignPut(String key) {
        try {
            return presigner.getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder()
                    .method(Method.PUT)
                    .bucket(properties.getBucket())
                    .object(key)
                    .expiry(properties.getPresignMinutes(), TimeUnit.MINUTES)
                    .build());
        } catch (Exception e) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "生成上传地址失败", e);
        }
    }
}
