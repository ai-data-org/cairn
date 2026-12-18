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
