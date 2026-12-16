package com.liusongbo.cairn.web.secret;

/**
 * 敏感字段（目前只有业务数据源密码）加解密的 SPI。
 *
 * <p>当前只有本地主密钥实现（{@link LocalMasterKeyCipher}，AES-256-GCM）。
 * 封装格式带提供者与密钥标识，未来接入 KMS/Vault 时可以按标识路由，
 * 不需要改动调用方。
 */
public interface SecretCipher {

    /** 是否已有可用的密钥。没有密钥时仍可注册无密码的数据源，但不能保存密码。 */
    boolean available();

    /** 密钥标识。写入 {@code password_key_id}，用于轮换时识别用哪把密钥加密。 */
    String keyId();

    /** 算法/提供者标识。写入 {@code password_alg}。 */
    String algorithm();

    /**
     * 加密。返回的密文封装为 {@code v1:<provider>:<keyId>:<base64>}。
     *
     * @param plaintext 明文
     * @param aad       附加认证数据（绑定到数据源 id，防止密文被搬到另一行）
     */
    String encrypt(String plaintext, String aad);

    /**
     * 解密。
     *
     * @throws IllegalStateException 密钥不可用、密钥标识不匹配或密文损坏
     */
    String decrypt(String ciphertext, String aad);
}
