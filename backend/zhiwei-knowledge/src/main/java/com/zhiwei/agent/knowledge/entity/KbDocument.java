package com.zhiwei.agent.knowledge.entity;

import com.zhiwei.agent.knowledge.domain.SecurityLevel;
import com.zhiwei.agent.common.enums.DocumentStatus;
import com.baomidou.mybatisplus.annotation.TableName;
import com.zhiwei.agent.common.db.entity.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 文档，映射表 kb_document。文件本体存在磁盘（可替换为 OSS），解析后的全文另存为 .txt 侧车文件供重建索引使用。
 * status 由 Java 维护，Python 只负责解析并在回调里报告结果。
 * <p>
 * 主键 id、created_at、updated_at、deleted（逻辑删除，0 正常 / 1 已删）继承自 {@link BaseEntity}。
 * 同一份文档在三处有副本：MySQL 本表（元数据与状态）、ES 索引 kb_document（标题+全文，供关键词检索），
 * Python 侧向量索引（chunk + embedding，供 RAG 召回）。三者以本表 id 关联。
 * <p>
 * 读写方：{@code DocumentService}（上传、回调、重试、删除）；{@code DocumentSearchService} 读取其字段写 ES。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("kb_document")
public class KbDocument extends BaseEntity {

    /** 所属知识库，对应 kb_document.kb_id，逻辑外键关联 knowledge_base.id。 */
    private Long kbId;

    /** 版本组：同一份资料的所有版本共享，取第一个版本的 ID。 */
    private Long versionGroupId;

    /** 版本号，从 1 开始。 */
    private Integer versionNo;

    /** 被哪个新版本取代（状态为 SUPERSEDED 时有值）。 */
    private Long supersededBy;

    /** 有效期：过期后不再用于回答；到期前 7 天提醒并生成修订任务。为空表示长期有效。 */
    private LocalDateTime expireAt;

    /** 所属租户。系统上下文（解析回调、死信）里按它给上传者发通知。 */
    private Long tenantId;

    /**
     * 上传者，对应 kb_document.owner_id，逻辑外键关联 sys_user.id。
     * 与知识库 owner 相同，冗余存储是为了"我的全部文档"列表和权限校验不必再查 knowledge_base。
     */
    private Long ownerId;

    /** 展示标题，对应 kb_document.title，取原始文件名去掉目录和扩展名，最长 120 字符。 */
    private String title;

    /** 用户上传时的原始文件名（含扩展名），对应 kb_document.file_name，仅用于展示与下载时的 Content-Disposition，不参与存储路径拼接。 */
    private String fileName;

    /** 小写扩展名，对应 kb_document.file_type，取值 pdf / docx / md / txt，Python 据此选择文本抽取器。 */
    private String fileType;

    /** 原始文件大小，单位字节，对应 kb_document.file_size，上限由 agent.storage.max-bytes 控制（默认 20MB）。 */
    private Long fileSize;

    /**
     * 相对上传根目录的存储路径，对应 kb_document.storage_path，格式 {@code yyyyMM/UUID.ext}。
     * 由服务端随机生成，读取时会再次校验不能越出根目录。
     */
    private String storagePath;

    /** 对象存储 bucket，对应 kb_document.bucket；迁移 bucket 时保留旧值便于回溯。 */
    private String bucket;

    /** 对象存储返回的 ETag（通常是 MD5），对应 kb_document.object_etag，用于校验文件完整性。 */
    private String objectEtag;

    /**
     * 原文 SHA-256 摘要，对应 kb_document.content_hash。
     * 同一知识库内内容完全相同的文档只保留一份：重复上传时直接返回已有文档，不重复占用存储与解析资源。
     */
    private String contentHash;

    /**
     * 解析状态，对应 kb_document.status，取值见 {@code DocumentStatus}：
     * <ul>
     *   <li>PENDING：已入库并投递解析任务，或失败后等待 30 秒自动重试；</li>
     *   <li>PROCESSING：Python 已取到任务、正在解析，由 Python 开始处理时上报；超过 10 分钟没有结果时允许用户手动重试；</li>
     *   <li>READY：解析、向量化、ES 索引全部完成，可以检索和问答；</li>
     *   <li>FAILED：重试次数耗尽、投递失败、ES 写入失败或进入死信，需用户手动重试。</li>
     * </ul>
     */
    private String status;

    /** 密级：1 公开 / 2 内部 / 3 机密。读者的可见密级（取各角色最大值）不低于它才能看到；上传者始终能看到。 */
    private Integer securityLevel;

    /** Python 切分出的片段数，对应 kb_document.chunk_count，READY 前为 0。运营看板的"片段总数"对它求和。 */
    private Integer chunkCount;

    /** 落盘全文的字符数（截断到 agent.knowledge.max-content-chars 之后的长度），对应 kb_document.char_count，单位字符。 */
    private Integer charCount;

    /**
     * 已失败次数，对应 kb_document.attempts。每次失败回调 +1，达到 {@code MqConstants.MAX_INGEST_ATTEMPTS}（3）落 FAILED；
     * 用户手动重试时清零。
     */
    private Integer attempts;

    /** 最近一次失败原因，对应 kb_document.error_message，最多保留 400 字符；成功或手动重试后置空。 */
    private String errorMessage;

    /**
     * 加密 PDF 的打开密码<b>密文</b>（{@code SecretCipher}），对应 kb_document.file_password；没有设置时为 null。
     * 用户在"重新解析"时填写，只在 AI 服务下载原文时随响应头交给它，从不出现在任何给前端的 DTO 里。
     */
    private String filePassword;

    /** 最近一次解析成功的时间，对应 kb_document.indexed_at；为空表示从未成功解析过。 */
    private LocalDateTime indexedAt;

    /**
     * 被回答引用的累计次数，对应 kb_document.cite_count。
     * 由对话服务发出的引用事件异步累加（先写 Redis，再定时批量刷入），用于运营后台的"知识质量"视图。
     */
    private Integer citeCount;

    /** 引用它的回答被点踩的累计次数，对应 kb_document.neg_count；与 citeCount 一起算差评率。 */
    private Integer negCount;

    /** 最近一次被引用的时间，对应 kb_document.last_cited_at；从未被引用为 null。 */
    private LocalDateTime lastCitedAt;

    // ------------------------------------------------------------------ 领域行为
    // 状态判断放在实体里：各个服务不再自己比较状态字符串、处理空值

    public DocumentStatus statusEnum() {
        return status == null ? DocumentStatus.PENDING : DocumentStatus.valueOf(status);
    }

    public boolean isReady() {
        return statusEnum() == DocumentStatus.READY;
    }

    /** 已被新版本取代：历史版本，只读、不参与检索与回答。 */
    public boolean isSuperseded() {
        return statusEnum() == DocumentStatus.SUPERSEDED;
    }

    public boolean isPending() {
        return statusEnum() == DocumentStatus.PENDING;
    }

    public boolean isProcessing() {
        return statusEnum() == DocumentStatus.PROCESSING;
    }

    /**
     * PDF 因为打开密码解析失败（还没提供，或提供的不对）。失败原因由 AI 服务给出，
     * 两种提示都含"打开密码"四个字，见 ai-service app/services/extract.py 的 PASSWORD_REQUIRED / PASSWORD_WRONG。
     */
    public boolean needsPassword() {
        return statusEnum() == DocumentStatus.FAILED && "pdf".equalsIgnoreCase(fileType)
                && errorMessage != null && errorMessage.contains("打开密码");
    }

    public boolean isExpiredAt(LocalDateTime now) {
        return expireAt != null && !expireAt.isAfter(now);
    }

    /**
     * 此刻能否被检索、被回答引用：只有解析完成（READY）且未过期的文档可以。
     * 解析中、失败、被取代的文档即使向量已经写进了检索库，也不能出现在回答里。
     */
    public boolean isAnswerableAt(LocalDateTime now) {
        return isReady() && !isExpiredAt(now);
    }

    /**
     * 能否手动重试解析：解析失败的可以；排队中 / 解析中超过 staleAfter 仍没有结果的，说明解析进程已经异常退出，也可以。
     * 已可检索、已被取代的不行——对一个被取代的旧版本重试，它会被重新解析成可检索，旧版本又回到了检索结果里。
     */
    public boolean isRetryableAt(LocalDateTime now, java.time.Duration staleAfter) {
        return switch (statusEnum()) {
            case FAILED -> true;
            case PENDING, PROCESSING -> getUpdatedAt() == null || getUpdatedAt().isBefore(now.minus(staleAfter));
            case READY, SUPERSEDED -> false;
        };
    }

    public SecurityLevel securityLevelEnum() {
        return SecurityLevel.of(securityLevel);
    }

    public boolean isConfidential() {
        return securityLevelEnum().isConfidential();
    }

    /** 版本组 ID：早期文档没有版本组时以自身 ID 为组。 */
    public Long versionGroup() {
        return versionGroupId == null ? getId() : versionGroupId;
    }

    public long fileSizeOrZero() {
        return fileSize == null ? 0 : fileSize;
    }
}
