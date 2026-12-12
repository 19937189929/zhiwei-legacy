package com.zhiwei.agent.knowledge.storage;

import com.zhiwei.agent.common.storage.DocumentFormat;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.zhiwei.agent.common.storage.ObjectKeys;
import com.zhiwei.agent.common.storage.ObjectStorage;
import com.zhiwei.agent.common.storage.ObjectStorageProperties;
import com.zhiwei.agent.knowledge.entity.KbDocument;
import com.zhiwei.agent.knowledge.mapper.KbDocumentMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 老版本本地磁盘存储 -> MinIO 的一次性迁移。
 * <p>
 * 项目最初把上传文件放在 {@code data/uploads/yyyyMM/*}、解析全文放在 {@code data/extracted/*.txt}。
 * 切换到对象存储后，历史文档的下载与重建索引会失效。这里在启动时把它们搬过去：
 * <ul>
 *   <li>原文件上传到 {@code uploads/{storage_path}}，并把 kb_document.storage_path 改写成带前缀的对象键；</li>
 *   <li>解析全文上传到 {@code extracted/{id}.txt}（键规则与老版本一致，不需要改库）。</li>
 * </ul>
 * 幂等：对象已存在（size 非 null）则跳过；storage_path 已带 uploads/ 前缀则跳过。
 * 本地目录不存在时直接返回，所以新部署的环境不会有任何额外开销。
 * <p>
 * 迁移完成后可以把 {@code agent.storage.legacy-migrate} 设为 false 永久关闭。
 */
@Component
public class LegacyStorageMigration implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(LegacyStorageMigration.class);

    private final KbDocumentMapper documentMapper;
    private final ObjectStorage objectStorage;
    /** 对象存储配置，迁移时把 bucket 一并写回数据库。 */
    private final ObjectStorageProperties properties;
    /** 老版本数据根目录，其下有 uploads/ 与 extracted/ 两个子目录。 */
    private final Path legacyRoot;
    /** 是否执行迁移，配置项 agent.storage.legacy-migrate，默认开启。 */
    private final boolean enabled;

    public LegacyStorageMigration(KbDocumentMapper documentMapper, ObjectStorage objectStorage,
                                  ObjectStorageProperties properties,
                                  @Value("${agent.storage.legacy-root:./data}") String legacyRoot,
                                  @Value("${agent.storage.legacy-migrate:true}") boolean enabled) {
        this.documentMapper = documentMapper;
        this.objectStorage = objectStorage;
        this.properties = properties;
        this.legacyRoot = Path.of(legacyRoot).toAbsolutePath().normalize();
        this.enabled = enabled;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!enabled) {
            return;
        }
        Path uploads = legacyRoot.resolve("uploads");
        Path extracted = legacyRoot.resolve("extracted");
        if (!Files.isDirectory(uploads) && !Files.isDirectory(extracted)) {
            return;
        }
        int files = 0;
        int texts = 0;
        List<KbDocument> documents = documentMapper.selectList(Wrappers.<KbDocument>lambdaQuery()
                .orderByAsc(KbDocument::getId));
        for (KbDocument document : documents) {
            files += migrateOriginal(document, uploads) ? 1 : 0;
            texts += migrateExtracted(document.getId(), extracted) ? 1 : 0;
        }
        if (files + texts > 0) {
            log.warn("legacy storage migrated to object storage: {} originals, {} extracted texts", files, texts);
        }
    }

    /** 迁移单个原文件；成功上传并改写数据库后返回 true。 */
    private boolean migrateOriginal(KbDocument document, Path uploads) {
        String path = document.getStoragePath();
        if (path == null || path.isBlank() || path.startsWith(ObjectKeys.UPLOAD)) {
            return false;
        }
        Path local = uploads.resolve(path).normalize();
        // 只处理确实位于老目录下的文件，防止 storage_path 被篡改后读到任意文件
        if (!local.startsWith(uploads) || !Files.isRegularFile(local)) {
            return false;
        }
        String key = ObjectKeys.UPLOAD + path;
        if (objectStorage.size(key) != null) {
            return false;
        }
        try {
            byte[] bytes = Files.readAllBytes(local);
            objectStorage.put(key, bytes, bytes.length, DocumentFormat.contentTypeOf(document.getFileType()));
            document.setStoragePath(key);
            document.setBucket(properties.getBucket());
            documentMapper.updateById(document);
            return true;
        } catch (Exception e) {
            log.warn("migrate legacy file {} failed: {}", path, e.getMessage());
            return false;
        }
    }

    /** 迁移解析全文；文件不存在或对象已存在时跳过。 */
    private boolean migrateExtracted(Long documentId, Path extracted) {
        Path local = extracted.resolve(documentId + ".txt");
        if (!Files.isRegularFile(local)) {
            return false;
        }
        String key = ObjectKeys.extracted(documentId);
        if (objectStorage.size(key) != null) {
            return false;
        }
        try {
            String text = Files.readString(local, StandardCharsets.UTF_8);
            objectStorage.putText(key, text, "text/plain;charset=utf-8");
            return true;
        } catch (Exception e) {
            log.warn("migrate legacy extracted text {} failed: {}", documentId, e.getMessage());
            return false;
        }
    }
}
