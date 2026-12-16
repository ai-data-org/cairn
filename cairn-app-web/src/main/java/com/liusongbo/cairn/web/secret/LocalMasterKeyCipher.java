package com.liusongbo.cairn.web.secret;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * 本地主密钥 AES-256-GCM 实现。
 *
 * <h2>密钥来源</h2>
 *
 * <p>主密钥是 32 字节（Base64 编码），来自 {@code CAIRN_MASTER_KEY}
 * 环境变量或 {@code CAIRN_MASTER_KEY_FILE} 指向的文件。
 * 启动时读入内存，不落库、不打印。
 *
 * <h2>密文封装</h2>
 *
 * <p>{@code v1:local:<keyId>:<base64(iv || ciphertext || tag)>}。
 * IV 每次随机 12 字节；AAD 绑定到数据源行（{@code datasource:<id>}），
 * 拿到密文也无法挪到另一行冒充。
 */
public final class LocalMasterKeyCipher implements SecretCipher {

    public static final String ALGORITHM = "AES-256-GCM";
    private static final String PROVIDER = "local";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKey key;
    private final String keyId;

    private LocalMasterKeyCipher(byte[] rawKey) {
        if (rawKey == null || rawKey.length != 32) {
            throw new IllegalArgumentException(
                    "主密钥必须是 32 字节（Base64 编码的 AES-256 密钥）");
        }
        this.key = new SecretKeySpec(rawKey, "AES");
        this.keyId = computeKeyId(rawKey);
    }

    /** 从 Base64 编码的 32 字节密钥构造。 */
    public static LocalMasterKeyCipher fromBase64(String base64) {
        if (base64 == null || base64.isBlank()) {
            throw new IllegalArgumentException("主密钥不能为空");
        }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(base64.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("主密钥不是合法的 Base64：" + e.getMessage(), e);
        }
        return new LocalMasterKeyCipher(raw);
    }

    /**
     * 按配置加载：显式值优先，其次环境变量 {@code CAIRN_MASTER_KEY} /
     * {@code CAIRN_MASTER_KEY_FILE}。都没有时返回不可用实现。
     */
    public static SecretCipher fromConfig(String masterKey, String masterKeyFile) {
        String value = firstNonBlank(masterKey, System.getenv("CAIRN_MASTER_KEY"));
        String file = firstNonBlank(masterKeyFile, System.getenv("CAIRN_MASTER_KEY_FILE"));
        if (value != null) {
            return fromBase64(value);
        }
        if (file != null) {
            try {
                return fromBase64(Files.readString(Path.of(file), StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new IllegalStateException(
                        "读取主密钥文件失败（" + file + "）：" + e.getMessage(), e);
            }
        }
        return Unavailable.INSTANCE;
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a.trim();
        }
        return b != null && !b.isBlank() ? b.trim() : null;
    }

    private static String computeKeyId(byte[] rawKey) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(rawKey);
            return HexFormat.of().formatHex(hash, 0, 8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public boolean available() {
        return true;
    }

    @Override
    public String keyId() {
        return keyId;
    }

    @Override
    public String algorithm() {
        return ALGORITHM;
    }

    @Override
    public String encrypt(String plaintext, String aad) {
        if (plaintext == null) {
            throw new IllegalArgumentException("明文不能为 null");
        }
        byte[] iv = new byte[IV_BYTES];
        RANDOM.nextBytes(iv);
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            if (aad != null) {
                c.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            }
            byte[] ct = c.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(ct, 0, combined, iv.length, ct.length);
            return "v1:" + PROVIDER + ":" + keyId + ":"
                    + Base64.getEncoder().encodeToString(combined);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("加密失败：" + e.getMessage(), e);
        }
    }

    @Override
    public String decrypt(String ciphertext, String aad) {
        if (ciphertext == null || ciphertext.isBlank()) {
            throw new IllegalArgumentException("密文不能为空");
        }
        String[] parts = ciphertext.split(":", 4);
        if (parts.length != 4 || !"v1".equals(parts[0]) || !PROVIDER.equals(parts[1])) {
            throw new IllegalStateException("无法识别的密文格式");
        }
        if (!keyId.equals(parts[2])) {
            throw new IllegalStateException(
                    "密文不是用当前主密钥加密的（密文 keyId=" + parts[2]
                            + "，当前 keyId=" + keyId + "）");
        }
        byte[] combined;
        try {
            combined = Base64.getDecoder().decode(parts[3]);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("密文不是合法的 Base64", e);
        }
        if (combined.length <= IV_BYTES) {
            throw new IllegalStateException("密文长度不合法");
        }
        byte[] iv = new byte[IV_BYTES];
        System.arraycopy(combined, 0, iv, 0, IV_BYTES);
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            if (aad != null) {
                c.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            }
            byte[] pt = c.doFinal(combined, IV_BYTES, combined.length - IV_BYTES);
            return new String(pt, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            // 认证失败最常见的原因是主密钥换了或 AAD 不匹配
            throw new IllegalStateException("解密失败（主密钥不匹配或密文被修改）", e);
        }
    }

    /** 没配置主密钥时使用。保存密码会明确报错，而不是静默存明文。 */
    public static final class Unavailable implements SecretCipher {

        public static final Unavailable INSTANCE = new Unavailable();

        private Unavailable() {
        }

        @Override
        public boolean available() {
            return false;
        }

        @Override
        public String keyId() {
            return "";
        }

        @Override
        public String algorithm() {
            return "";
        }

        @Override
        public String encrypt(String plaintext, String aad) {
            throw new IllegalStateException(
                    "未配置主密钥（CAIRN_MASTER_KEY 或 CAIRN_MASTER_KEY_FILE），"
                            + "无法保存数据源密码。");
        }

        @Override
        public String decrypt(String ciphertext, String aad) {
            throw new IllegalStateException(
                    "未配置主密钥（CAIRN_MASTER_KEY 或 CAIRN_MASTER_KEY_FILE），"
                            + "无法解密数据源密码。");
        }
    }
}
