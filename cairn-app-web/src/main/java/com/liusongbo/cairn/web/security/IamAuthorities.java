package com.liusongbo.cairn.web.security;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * IAM 主体 → Spring Security authorities 的统一映射。
 *
 * <p>roles → {@code ROLE_*}、permissions → {@code PERM_*}、scope → {@code SCOPE_*}。
 * 与 {@code IamIntrospector} 的约定保持一致，这样 Bearer 与浏览器会话两种认证路径
 * 得到相同的权限视图，不会出现「同一用户，接口权限不同」。
 */
public final class IamAuthorities {

    private IamAuthorities() {
    }

    public static Set<GrantedAuthority> fromAttributes(java.util.Map<String, Object> attributes) {
        Set<GrantedAuthority> out = new LinkedHashSet<>();
        if (attributes == null) {
            return out;
        }
        add(out, "ROLE_", attributes.get("roles"));
        add(out, "PERM_", attributes.get("permissions"));
        add(out, "SCOPE_", attributes.get("scope"));
        return out;
    }

    /** 在已有关键 authorities 基础上补 IAM 权限（登录成功时用）。 */
    public static Collection<GrantedAuthority> merge(
            Collection<? extends GrantedAuthority> base, java.util.Map<String, Object> attributes) {
        Set<GrantedAuthority> out = new LinkedHashSet<>();
        if (base != null) {
            out.addAll(base);
        }
        out.addAll(fromAttributes(attributes));
        return new ArrayList<>(out);
    }

    private static void add(Set<GrantedAuthority> out, String prefix, Object raw) {
        if (raw == null) {
            return;
        }
        if (raw instanceof Collection<?> c) {
            for (Object o : c) {
                if (o != null) {
                    String s = String.valueOf(o);
                    if (!s.isBlank()) {
                        out.add(new SimpleGrantedAuthority(prefix + s));
                    }
                }
            }
            return;
        }
        String s = String.valueOf(raw);
        if (!s.isBlank()) {
            out.add(new SimpleGrantedAuthority(prefix + s));
        }
    }
}
