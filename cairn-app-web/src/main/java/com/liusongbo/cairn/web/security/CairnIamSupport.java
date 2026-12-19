package com.liusongbo.cairn.web.security;

import com.liusongbo.cairn.spec.auth.Principal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * IAM 模式下的身份读取助手（供控制器与服务共用）。
 */
public final class CairnIamSupport {

    private CairnIamSupport() {
    }

    /**
     * 当前请求的已认证主体，映射为 Cairn Principal。
     * 未认证/无主体时返回 {@link Principal#anonymous()}（fail-closed）。
     */
    public static Principal currentPrincipal() {
        return IamPrincipalMapper.current();
    }

    /** 当前认证是否来自已登录用户（非匿名）。 */
    public static boolean isAuthenticated() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        return a != null && a.isAuthenticated()
                && !(a instanceof org.springframework.security.authentication.AnonymousAuthenticationToken);
    }

    /**
     * 操作人（版本 createdBy/updatedBy、策略 updatedBy、评论 author 等）。
     *
     * <p>IAM 已认证时**以登录用户名为准**，忽略客户端传来的 {@code by}/{@code author}：
     * 否则任何人都能自报身份，审计记录不可信。IAM 未认证（IAM 关闭的旧模式）时
     * 沿用客户端给出的值，缺失用 {@code fallback}。
     */
    public static String actorOr(String requested, String fallback) {
        if (isAuthenticated()) {
            Principal p = currentPrincipal();
            if (p != null && p.userId() != null && !p.userId().isBlank()
                    && !"<anonymous>".equals(p.userId())) {
                return p.userId();
            }
        }
        return requested == null ? fallback : requested;
    }

    /** 控制台 SPA 的路径前缀：登录后只允许回到这里。 */
    public static final String CONSOLE_PREFIX = "/console";

    /**
     * 校验登录后回跳地址：只接受控制台（{@code /console/...}）的站内绝对路径。
     *
     * <p>拒绝 {@code //host}、反斜杠（浏览器会把 {@code /\host} 当成协议相对地址）
     * 与控制字符，防止开放重定向；也不允许跳到 {@code /api/**} 等非页面路径。
     */
    public static String safeReturnTo(String returnTo) {
        if (returnTo == null || returnTo.isEmpty()
                || !returnTo.startsWith(CONSOLE_PREFIX)
                || (returnTo.length() > CONSOLE_PREFIX.length()
                        && returnTo.charAt(CONSOLE_PREFIX.length()) != '/')
                || returnTo.startsWith("//")
                || returnTo.contains("\\")
                || returnTo.indexOf('\r') >= 0 || returnTo.indexOf('\n') >= 0) {
            return null;
        }
        return returnTo;
    }

    /**
     * 旧模式：从 {@code X-Cairn-*} 头读取身份。
     * 仅当 {@code cairn.iam.enabled=false} 时使用。
     */
    public static Principal fromCairnHeaders(HttpServletRequest request) {
        String user = request.getHeader("X-Cairn-User");
        if (user == null || user.isBlank()) {
            return Principal.anonymous();
        }
        java.util.Set<String> roles = new java.util.LinkedHashSet<>();
        String roleHeader = request.getHeader("X-Cairn-Roles");
        if (roleHeader != null) {
            for (String r : roleHeader.split(",")) {
                if (!r.isBlank()) {
                    roles.add(r.trim());
                }
            }
        }
        java.util.Map<String, String> attrs = new java.util.LinkedHashMap<>();
        var names = request.getHeaderNames();
        while (names != null && names.hasMoreElements()) {
            String k = names.nextElement();
            if (k == null || !k.toLowerCase(java.util.Locale.ROOT).startsWith("x-cairn-attr-")) {
                continue;
            }
            String raw = request.getHeader(k);
            if (raw == null) {
                continue;
            }
            attrs.put(k.substring("X-Cairn-Attr-".length()).toLowerCase(java.util.Locale.ROOT),
                    urlDecode(raw));
        }
        return new Principal(user, roles, attrs);
    }

    private static String urlDecode(String s) {
        try {
            return java.net.URLDecoder.decode(s, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return s;
        }
    }
}
