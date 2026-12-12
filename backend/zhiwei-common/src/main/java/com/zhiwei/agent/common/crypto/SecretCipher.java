package com.zhiwei.agent.common.crypto;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 敏感配置的加解密：企业接入的模型服务 API 密钥、加密 PDF 的打开密码。
 * <p>
 * 保存后 MySQL（含导出、备份）、服务间传输、AI 服务的内存缓存里都只有密文；
 * 只有真正要用的那一刻（调用模型接口、打开 PDF），AI 服务才在内存里解密。
 * <p>
 * 算法：AES-256-GCM，12 字节随机 IV，128 位认证标签。格式 {@code v1:Base64(IV || 密文 || 标签)}，
 * 前缀留给以后换算法。AES 密钥 = SHA-256("zhiwei-ai-provider:" + INTERNAL_TOKEN)（派生标签沿用最初只给模型密钥用时的名字，改了旧密文就解不开）：
 * INTERNAL_TOKEN 是部署时随机生成、Java 与 AI 服务两侧本来就共享的密钥，不必再多维护一个；
 * 代价是更换 INTERNAL_TOKEN 后旧密文无法解密，需要在页面上重新填一次（页面会提示）。
 * AI 服务 {@code app/services/provider.py} 用同样的规则解密，两边必须一致。
 */
public class SecretCipher {

    private static final String PREFIX = "v1:";
    private static final String DERIVE_LABEL = "zhiwei-ai-provider:";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKeySpec key;

    /**
     * @param secret 派生 AES 密钥用的原文，部署时传 INTERNAL_TOKEN（由 WebCommonConfiguration 注册为 Bean）
     */
    public SecretCipher(String secret) {
        this.key = deriveKey(secret);
    }

    public String encrypt(String plain) {
        try {
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] body = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + body.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(body, 0, out, iv.length, body.length);
            return PREFIX + Base64.getEncoder().encodeToString(out);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("encrypt provider secret failed", e);
        }
    }

    /**
     * 解密；格式不对、被篡改或 INTERNAL_TOKEN 已更换时抛 {@link IllegalArgumentException}。
     */
    public String decrypt(String stored) {
        if (stored == null || !stored.startsWith(PREFIX)) {
            throw new IllegalArgumentException("unsupported secret format");
        }
        try {
            byte[] raw = Base64.getDecoder().decode(stored.substring(PREFIX.length()));
            if (raw.length <= IV_BYTES) {
                throw new IllegalArgumentException("secret too short");
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, raw, 0, IV_BYTES));
            byte[] plain = cipher.doFinal(raw, IV_BYTES, raw.length - IV_BYTES);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalArgumentException("decrypt provider secret failed", e);
        }
    }

    /**
     * 页面上展示的掩码：前 3 位 + 后 4 位，如 {@code sk-…a1b2}。太短的密钥只显示后 2 位，避免掩码泄露大半原文。
     */
    public static String mask(String plain) {
        if (plain == null || plain.isEmpty()) {
            return "";
        }
        if (plain.length() <= 10) {
            return "…" + plain.substring(Math.max(0, plain.length() - 2));
        }
        return plain.substring(0, 3) + "…" + plain.substring(plain.length() - 4);
    }

    private static SecretKeySpec deriveKey(String secret) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((DERIVE_LABEL + secret).getBytes(StandardCharsets.UTF_8));
            return new SecretKeySpec(digest, "AES");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
