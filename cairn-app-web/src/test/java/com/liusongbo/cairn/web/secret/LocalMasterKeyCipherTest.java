package com.liusongbo.cairn.web.secret;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("本地主密钥加密")
class LocalMasterKeyCipherTest {

    private static LocalMasterKeyCipher cipher(byte fill) {
        byte[] key = new byte[32];
        java.util.Arrays.fill(key, fill);
        return LocalMasterKeyCipher.fromBase64(Base64.getEncoder().encodeToString(key));
    }

    @Test
    @DisplayName("加解密往返，密文不含明文且带版本/提供者/密钥标识")
    void roundTrip() {
        var c = cipher((byte) 7);
        String enc = c.encrypt("s3cret", "datasource:1");

        assertThat(enc).startsWith("v1:local:" + c.keyId() + ":")
                .doesNotContain("s3cret");
        assertThat(c.decrypt(enc, "datasource:1")).isEqualTo("s3cret");
    }

    @Test
    @DisplayName("每次加密 IV 不同，密文不同")
    void randomIv() {
        var c = cipher((byte) 7);
        String a = c.encrypt("same", "datasource:1");
        String b = c.encrypt("same", "datasource:1");
        assertThat(a).isNotEqualTo(b);
        assertThat(c.decrypt(a, "datasource:1")).isEqualTo("same");
        assertThat(c.decrypt(b, "datasource:1")).isEqualTo("same");
    }

    @Test
    @DisplayName("AAD 不匹配（密文被挪到另一行）解密失败")
    void aadBound() {
        var c = cipher((byte) 7);
        String enc = c.encrypt("pw", "datasource:1");
        assertThatThrownBy(() -> c.decrypt(enc, "datasource:2"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("换主密钥后旧密文解不开（keyId 不匹配）")
    void wrongKey() {
        String enc = cipher((byte) 7).encrypt("pw", "datasource:1");
        assertThatThrownBy(() -> cipher((byte) 8).decrypt(enc, "datasource:1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("主密钥");
    }

    @Test
    @DisplayName("密钥长度不是 32 字节 → 拒绝")
    void badKeyLength() {
        assertThatThrownBy(() -> LocalMasterKeyCipher.fromBase64("YWJj"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("未配置主密钥时不可用，加密明确报错")
    void unavailable() {
        assertThat(LocalMasterKeyCipher.Unavailable.INSTANCE.available()).isFalse();
        assertThatThrownBy(() -> LocalMasterKeyCipher.Unavailable.INSTANCE
                .encrypt("x", "a")).isInstanceOf(IllegalStateException.class);
    }
}
