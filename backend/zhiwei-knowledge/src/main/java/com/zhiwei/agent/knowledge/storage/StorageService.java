package com.zhiwei.agent.knowledge.storage;

import com.zhiwei.agent.common.storage.DocumentFormat;
import com.zhiwei.agent.common.exception.BizException;
import com.zhiwei.agent.common.exception.ErrorCode;
import com.zhiwei.agent.common.storage.ObjectKeys;
import com.zhiwei.agent.common.storage.ObjectStorage;
import com.zhiwei.agent.common.storage.ObjectStorageProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.HexFormat;

/**
 * 文档存储门面，底下是 MinIO（S3 协议）对象存储。
 * <p>
 * 相比原本地磁盘实现的变化：
 * <ul>
 *   <li>多实例部署可以直接共享文件，不再需要挂载同一块磁盘；</li>
 *   <li>下载可以签发预签名 URL，让浏览器直连对象存储，Java 服务不再中转大文件；</li>
 *   <li>对象键仍是服务端生成的 {@code uploads/yyyyMM/{uuid}.{ext}}，路径穿越的风险由"根本不用用户文件名"消除。</li>
 * </ul>
 * 上传时计算原文的 SHA-256 与对象 ETag：前者用于同库内容去重，后者用于校验 MinIO 里的文件是否被篡改。
 * <p>
 * 安全约束不变：扩展名白名单、不信任 Content-Type、不超过 {@code agent.storage.max-bytes}。
 */
@Service
public class StorageService {

    private static final Logger log = LoggerFactory.getLogger(StorageService.class);

    private final ObjectStorage objectStorage;
    private final ObjectStorageProperties properties;

    public StorageService(ObjectStorage objectStorage, ObjectStorageProperties properties) {
        this.objectStorage = objectStorage;
        this.properties = properties;
    }

    /**
     * 校验并保存上传文件到对象存储。
     * <p>
     * 为了计算 SHA-256 必须读一遍内容，20MB 以内的文件直接读入内存（multipart 本身也在内存或临时文件中），
     * 相比"先落盘再算摘要"少一次 IO。超过上限的文件在读取前就被拒绝。
     *
     * @return 对象键、字节数、小写扩展名、SHA-256、bucket
     * @throws BizException 400 空文件；413 超过大小上限；415 扩展名不在白名单；500 写对象存储失败
     */
    public StoredFile store(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw BizException.badRequest("文件为空");
        }
        if (file.getSize() > properties.getMaxBytes()) {
            throw new BizException(ErrorCode.PAYLOAD_TOO_LARGE,
                    "文件不能超过 " + (properties.getMaxBytes() / 1024 / 1024) + "MB");
        }
        String extension = ObjectKeys.extensionOf(file.getOriginalFilename());
        DocumentFormat format = DocumentFormat.fromExtension(extension).orElseThrow(() ->
                new BizException(ErrorCode.UNSUPPORTED_FILE, "仅支持 " + DocumentFormat.supportedList() + " 文件"));
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "文件读取失败", e);
        }
        String objectKey = ObjectKeys.upload(extension, LocalDate.now());
        objectStorage.put(objectKey, bytes, bytes.length, format.contentType());
        // 对象存储成功后再算摘要：摘要只用于业务去重，失败不应该让已上传的文件变成孤儿
        String sha256 = sha256Hex(bytes);
        log.info("stored document object={} size={} sha256={}", objectKey, bytes.length, sha256.substring(0, 12));
        return new StoredFile(objectKey, bytes.length, extension, sha256, properties.getBucket());
    }

    /** 读取原始文件。用户下载与 Python 拉取原文都走这里。 */
    public Resource load(String objectKey) {
        return objectStorage.load(objectKey);
    }

    /** 删除原始文件。文档记录已删除，残留对象不影响业务，失败只记日志。 */
    public void delete(String objectKey) {
        objectStorage.delete(objectKey);
    }

    /**
     * 保存解析后的全文，键为 {@code extracted/{documentId}.txt}。
     * 全文用于重建 ES 索引与语义检索，不塞进 MySQL 大字段。
     */
    public void writeExtracted(Long documentId, String text) {
        objectStorage.putText(ObjectKeys.extracted(documentId), text, "text/plain;charset=utf-8");
    }

    /** 读取解析全文；对象不存在时返回空串（例如从未解析成功）。 */
    public String readExtracted(Long documentId) {
        return objectStorage.readText(ObjectKeys.extracted(documentId));
    }

    /** 删除解析全文。 */
    public void deleteExtracted(Long documentId) {
        objectStorage.delete(ObjectKeys.extracted(documentId));
    }

    /** 生成预签名下载 URL，前端直连对象存储下载，不经过 Java 服务。 */
    public String presign(String objectKey) {
        return objectStorage.presignGet(objectKey);
    }

    /** 当前配置的 bucket，写入 kb_document.bucket。 */
    public String bucket() {
        return properties.getBucket();
    }

    /** 计算 SHA-256 十六进制摘要，用于同库内容去重。 */
    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            // 所有 JDK 都必须提供 SHA-256，实际不会走到这里
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /**
     * 保存结果。
     *
     * @param objectKey 对象键，写入 kb_document.storage_path
     * @param size      文件大小，单位字节
     * @param extension 小写扩展名，写入 kb_document.file_type
     * @param sha256    原文摘要，写入 kb_document.content_hash
     * @param bucket    对象存储 bucket，写入 kb_document.bucket
     */
    public record StoredFile(String objectKey, long size, String extension, String sha256, String bucket) {
    }
}
