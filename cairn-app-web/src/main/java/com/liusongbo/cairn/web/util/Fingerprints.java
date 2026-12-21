package com.liusongbo.cairn.web.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 运行态配置的指纹工具：把数据库里的配置行拼成规范化字符串并取 SHA-256，
 * 供多实例同步判断「库里的状态是否变了」。
 *
 * <p>只用于进程内比较，不落库、不写日志（参与拼接的字段可能含密文）。
 */
public final class Fingerprints {

    private Fingerprints() {
    }

    /** 把任意个字段拼成无歧义的规范串：每段带长度前缀，null 有单独标记。 */
    public static String canonical(Object... parts) {
        StringBuilder sb = new StringBuilder();
        for (Object p : parts) {
            if (p == null) {
                sb.append("~;");
            } else {
                String s = String.valueOf(p);
                sb.append(s.length()).append(':').append(s).append(';');
            }
        }
        return sb.toString();
    }

    /** SHA-256 十六进制摘要。 */
    public static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(Character.forDigit((b >>> 4) & 0x0f, 16));
                sb.append(Character.forDigit(b & 0x0f, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256 实现", e);
        }
    }
}
