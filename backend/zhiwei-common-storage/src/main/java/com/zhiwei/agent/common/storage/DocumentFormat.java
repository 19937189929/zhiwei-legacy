package com.zhiwei.agent.common.storage;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 知识库支持的文档格式。上传校验、对象元数据的 Content-Type 都以它为准，新增格式只改这里。
 * <p>
 * 只信任扩展名，不信任客户端随意指定的 Content-Type；写进对象元数据的类型由服务端决定，
 * 浏览器下载时不会把上传的文件当成 HTML 渲染。
 */
public enum DocumentFormat {

    PDF("pdf", "application/pdf"),
    DOCX("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
    MARKDOWN("md", "text/markdown;charset=utf-8"),
    TEXT("txt", "text/plain;charset=utf-8");

    private final String extension;
    private final String contentType;

    DocumentFormat(String extension, String contentType) {
        this.extension = extension;
        this.contentType = contentType;
    }

    public String extension() {
        return extension;
    }

    public String contentType() {
        return contentType;
    }

    /** 按扩展名（不区分大小写）找格式；不支持的扩展名返回 empty。 */
    public static Optional<DocumentFormat> fromExtension(String extension) {
        if (extension == null) {
            return Optional.empty();
        }
        String normalized = extension.strip().toLowerCase(Locale.ROOT);
        return Arrays.stream(values()).filter(f -> f.extension.equals(normalized)).findFirst();
    }

    /** 已知扩展名的 Content-Type；未知的按纯文本处理（历史数据迁移时用）。 */
    public static String contentTypeOf(String extension) {
        return fromExtension(extension).orElse(TEXT).contentType;
    }

    /** 给用户看的支持列表，如 "pdf、docx、md、txt"。 */
    public static String supportedList() {
        return Arrays.stream(values()).map(DocumentFormat::extension).collect(Collectors.joining("、"));
    }
}
