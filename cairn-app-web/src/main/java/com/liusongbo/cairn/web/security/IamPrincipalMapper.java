package com.liusongbo.cairn.web.security;

import com.liusongbo.cairn.spec.auth.Principal;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.OAuth2AuthenticatedPrincipal;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 把 IAM 主体映射为 Cairn 的 {@link Principal}。
 *
 * <h2>映射规则</h2>
 *
 * <ul>
 *   <li>{@code userId} = IAM {@code username}：审计记录用它，真实、稳定、可追溯</li>
 *   <li>{@code roles} = IAM {@code roles}：驱动既有的 {@code RuleBasedPolicy} 角色规则</li>
 *   <li>{@code attrs} 写入组织维度与身份展示信息，供行级策略使用：
 *       {@code org_id}、{@code org_code}、{@code org_path}、{@code org_code_path}、
 *       {@code org_paths}、{@code org_code_paths}、{@code display_name}、{@code tenant}。
 *       多值列表先以英文逗号拼接（阶段 4 再做多值/前缀匹配的规范化）</li>
 * </ul>
 *
 * <p><b>fail-closed</b>：拿不到已认证主体时返回 {@link Principal#anonymous()}
 * （无角色、无属性）—— 策略侧对空角色/空属性一律拒绝，不会退化成全放行。
 */
public final class IamPrincipalMapper {

    private IamPrincipalMapper() {
    }

    /** 当前线程安全上下文里的已认证主体，映射为 Cairn Principal。 */
    public static Principal current() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth instanceof org.springframework.security.authentication.AnonymousAuthenticationToken) {
            return Principal.anonymous();
        }
        Object p = auth.getPrincipal();
        if (p instanceof OAuth2AuthenticatedPrincipal oauth) {
            return fromAttributes(oauth.getAttributes(), oauth.getName());
        }
        if (p instanceof org.springframework.security.core.userdetails.UserDetails ud) {
            Set<String> roles = new LinkedHashSet<>();
            ud.getAuthorities().forEach(a -> {
                if (a.getAuthority().startsWith("ROLE_")) {
                    roles.add(a.getAuthority().substring("ROLE_".length()));
                }
            });
            return new Principal(ud.getUsername(), roles, Map.of());
        }
        if (auth.getName() != null && !auth.getName().isBlank()) {
            return new Principal(auth.getName(), roleNames(auth.getAuthorities()), Map.of());
        }
        return Principal.anonymous();
    }

    /** 从 OAuth2 主体 attributes 映射（Bearer 内省与浏览器登录共用）。 */
    public static Principal fromAttributes(Map<String, Object> attributes) {
        if (attributes == null || attributes.isEmpty()) {
            return Principal.anonymous();
        }
        String username = str(attributes.get("username"));
        if (username == null || username.isBlank()) {
            username = str(attributes.get("sub"));
        }
        if (username == null || username.isBlank()) {
            username = str(attributes.get("preferred_username"));
        }
        if (username == null || username.isBlank()) {
            return Principal.anonymous();
        }
        return fromAttributes(attributes, username);
    }

    public static Principal fromAttributes(Map<String, Object> attributes, String fallbackUser) {
        if (attributes == null || attributes.isEmpty()) {
            return fallbackUser == null || fallbackUser.isBlank()
                    ? Principal.anonymous()
                    : new Principal(fallbackUser, Set.of(), Map.of());
        }
        String username = str(attributes.get("username"));
        if (username == null || username.isBlank()) {
            username = str(attributes.get("sub"));
        }
        if (username == null || username.isBlank()) {
            username = str(attributes.get("preferred_username"));
        }
        if (username == null || username.isBlank()) {
            username = fallbackUser;
        }
        if (username == null || username.isBlank()) {
            return Principal.anonymous();
        }

        Set<String> roles = stringSet(attributes.get("roles"));
        Map<String, String> attrs = new LinkedHashMap<>();
        put(attrs, "org_id", attributes.get("orgId"));
        put(attrs, "org_code", attributes.get("orgCode"));
        put(attrs, "org_path", attributes.get("orgPath"));
        put(attrs, "org_code_path", attributes.get("orgCodePath"));
        put(attrs, "org_paths", join(attributes.get("orgPaths")));
        put(attrs, "org_code_paths", join(attributes.get("orgCodePaths")));
        put(attrs, "display_name", attributes.get("displayName"));
        put(attrs, "tenant", attributes.get("tenant"));

        return new Principal(username, roles, attrs);
    }

    /** 当前主体拥有的功能权限码（来自 {@code PERM_*} authority）。 */
    public static Set<String> currentPermissions() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        Set<String> out = new LinkedHashSet<>();
        if (auth == null || auth.getAuthorities() == null) {
            return out;
        }
        auth.getAuthorities().forEach(a -> {
            String v = a.getAuthority();
            if (v != null && v.startsWith("PERM_")) {
                out.add(v.substring("PERM_".length()));
            }
        });
        return out;
    }

    /** 当前主体的展示名（IAM displayName），缺失时退回 username。 */
    public static String currentDisplayName() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof OAuth2AuthenticatedPrincipal oauth) {
            String d = str(oauth.getAttributes().get("displayName"));
            if (d != null && !d.isBlank()) {
                return d;
            }
            String u = str(oauth.getAttributes().get("username"));
            if (u != null && !u.isBlank()) {
                return u;
            }
            return oauth.getName();
        }
        return auth != null ? auth.getName() : null;
    }

    /** 从当前 OAuth2 主体 attributes 取原始 map（供 /bff/me 输出完整字段）。 */
    public static Map<String, Object> currentAttributes() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof OAuth2AuthenticatedPrincipal oauth) {
            return oauth.getAttributes();
        }
        return Map.of();
    }

    // ── 小工具 ──

    private static Set<String> roleNames(Collection<? extends org.springframework.security.core.GrantedAuthority> authorities) {
        Set<String> roles = new LinkedHashSet<>();
        if (authorities == null) {
            return roles;
        }
        for (var a : authorities) {
            String v = a.getAuthority();
            if (v != null && v.startsWith("ROLE_")) {
                roles.add(v.substring("ROLE_".length()));
            }
        }
        return roles;
    }

    private static Set<String> stringSet(Object v) {
        Set<String> out = new LinkedHashSet<>();
        if (v instanceof Collection<?> c) {
            for (Object o : c) {
                if (o != null) {
                    String s = String.valueOf(o);
                    if (!s.isBlank()) {
                        out.add(s);
                    }
                }
            }
        } else if (v instanceof String s) {
            for (String part : s.split(",")) {
                if (!part.isBlank()) {
                    out.add(part.trim());
                }
            }
        }
        return out;
    }

    private static String join(Object v) {
        if (v instanceof Collection<?> c) {
            StringBuilder sb = new StringBuilder();
            for (Object o : c) {
                if (o == null) continue;
                String s = String.valueOf(o);
                if (s.isBlank()) continue;
                if (sb.length() > 0) sb.append(',');
                sb.append(s);
            }
            return sb.toString();
        }
        return str(v);
    }

    private static void put(Map<String, String> attrs, String key, Object value) {
        if (value == null) return;
        if (value instanceof Collection<?> c) {
            String joined = join(c);
            if (!joined.isBlank()) attrs.put(key, joined);
            return;
        }
        String s = String.valueOf(value);
        if (!s.isBlank()) attrs.put(key, s);
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
