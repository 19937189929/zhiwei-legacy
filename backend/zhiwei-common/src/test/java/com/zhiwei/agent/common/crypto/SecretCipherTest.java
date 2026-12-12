package com.zhiwei.agent.common.crypto;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 敏感配置（模型服务密钥、PDF 打开密码）的加解密：AI 服务（app/services/provider.py）按同样的规则解密，
 * 跨语言兼容由 ai-service 的 test_provider.py 用这里生成的格式验证。
 */
class SecretCipherTest {

    private final SecretCipher cipher = new SecretCipher("internal-token-for-test");

    @Test
    void roundTripAndRandomIv() {
        String a = cipher.encrypt("sk-relay-1234567890abcd");
        String b = cipher.encrypt("sk-relay-1234567890abcd");
        assertThat(a).startsWith("v1:").doesNotContain("sk-relay");
        // 每次随机 IV：同一个密钥两次加密结果不同，库里看不出两个版本用的是不是同一个密钥
        assertThat(a).isNotEqualTo(b);
        assertThat(cipher.decrypt(a)).isEqualTo("sk-relay-1234567890abcd");
    }

    @Test
    void otherTokenCannotDecrypt() {
        String stored = cipher.encrypt("sk-secret");
        // INTERNAL_TOKEN 更换后旧密文解不开，调用方据此提示"重新填写"
        assertThatThrownBy(() -> new SecretCipher("another-token").decrypt(stored))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void tamperedOrMalformedIsRejected() {
        byte[] raw = Base64.getDecoder().decode(cipher.encrypt("sk-secret").substring(3));
        raw[raw.length - 1] ^= 1;
        String tampered = "v1:" + Base64.getEncoder().encodeToString(raw);
        assertThatThrownBy(() -> cipher.decrypt(tampered)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cipher.decrypt("sk-plain")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cipher.decrypt("v1:" + Base64.getEncoder()
                .encodeToString("short".getBytes(StandardCharsets.UTF_8)))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void maskShowsOnlyEnds() {
        assertThat(SecretCipher.mask("sk-relay-1234567890abcd")).isEqualTo("sk-…abcd");
        assertThat(SecretCipher.mask("short1234")).isEqualTo("…34");
        assertThat(SecretCipher.mask("")).isEmpty();
    }
}
