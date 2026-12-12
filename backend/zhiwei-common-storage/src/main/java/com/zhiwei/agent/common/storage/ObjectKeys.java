package com.zhiwei.agent.common.storage;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.UUID;

/**
 * 对象键（object key）规范。允许上传的格式见 {@link DocumentFormat}。
 * <p>
 * 对象键全部由服务端生成，格式 {@code uploads/yyyyMM/{uuid}.{ext}}：
 * <ul>
 *   <li>不使用用户文件名 —— 杜绝 {@code ../} 路径穿越、同名覆盖、超长文件名；</li>
 *   <li>按月份分目录 —— 单目录对象过多时控制台列举会变慢，也便于按生命周期规则清理；</li>
 *   <li>UUID —— 并发上传同名文件不会互相覆盖。</li>
 * </ul>
 * 原文、解析全文、导出报表放在不同前缀下，便于分别设置权限与生命周期。
 */
public final class ObjectKeys {

    /** 原始上传文件前缀。 */
    public static final String UPLOAD = "uploads/";
    /** 解析后的全文前缀，键为 {@code extracted/{documentId}.txt}。 */
    public static final String EXTRACTED = "extracted/";
    /** 导出报表前缀。 */
    public static final String EXPORT = "exports/";

    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyyMM");

    private ObjectKeys() {
    }

    /** 生成原始文件的对象键。 */
    public static String upload(String extension, LocalDate date) {
        return UPLOAD + date.format(MONTH) + "/" + UUID.randomUUID() + "." + extension;
    }

    /** 解析全文的对象键。文档 ID 是雪花 ID，天然唯一。 */
    public static String extracted(Long documentId) {
        return EXTRACTED + documentId + ".txt";
    }

    /** 导出文件的对象键。 */
    public static String export(Long taskId) {
        return EXPORT + taskId + ".csv";
    }

    /**
     * 取扩展名并转小写。
     *
     * @param fileName 用户上传的原始文件名
     * @return 小写扩展名；没有扩展名时返回 empty
     */
    public static String extensionOf(String fileName) {
        if (fileName == null) {
            return "";
        }
        // 旧版浏览器可能带完整 Windows 路径
        String name = fileName.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        // dot > 0：".env" 这类隐藏文件名没有扩展名
        return dot > 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }
}
