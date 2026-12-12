package com.zhiwei.agent.user.support;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 刷新令牌摘要。用 SHA-256 而不是 BCrypt：这里是高熵随机串，不需要慢哈希；
 * 更重要的是刷新时要按摘要查库，BCrypt 每次加盐无法等值查询。
 */
public final class Hashes {

    private Hashes() {
    }

    /**
     * 计算 UTF-8 字符串的 SHA-256，返回 64 位小写十六进制。
     * 每个字节拆成高 4 位和低 4 位，分别转成一个十六进制字符；不用 String.format 是因为它在循环里开销明显更大。
     */
    public static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                builder.append(Character.forDigit((b >> 4) & 0xF, 16));
                builder.append(Character.forDigit(b & 0xF, 16));
            }
            return builder.toString();
        } catch (NoSuchAlgorithmException e) {
            // Java 规范要求所有 JDK 都必须提供 SHA-256，实际不会走到这里
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
