package com.zhiwei.agent.common.util;

/**
 * 文本摘要等小工具。只放无处安放、又确实被多处使用的逻辑。
 */
public final class Texts {

    private Texts() {
    }

    /**
     * 去掉首尾空白后截断，超长时末尾用省略号表示；null 返回空串。
     * <p>
     * 结果长度保证不超过 maxLength（省略号本身占一个字符），所以可以直接传 VARCHAR(n) 的 n。
     * 长度按 Unicode 码点计算，与 MySQL utf8mb4 的字符计数一致，也不会把 emoji 这类代理对字符切成两半。
     */
    public static String truncate(String text, int maxLength) {
        if (text == null || maxLength <= 0) {
            return "";
        }
        String normalized = text.strip();
        if (normalized.codePointCount(0, normalized.length()) <= maxLength) {
            return normalized;
        }
        // offsetByCodePoints 把"前 maxLength - 1 个码点"换算成 char 下标，再拼上省略号，总长正好是 maxLength
        int end = normalized.offsetByCodePoints(0, maxLength - 1);
        return normalized.substring(0, end) + "…";
    }

    /** null、空串、全是空白字符都视为空。 */
    public static boolean isBlank(String text) {
        return text == null || text.isBlank();
    }
}
