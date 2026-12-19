package com.liusongbo.cairn.web.security;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * {@code @PreAuthorize("@perm.has('...')")} 背后的判定。
 *
 * <h2>判据只有一条：内省回来的权限码里有没有它</h2>
 *
 * <p>与 IAM 侧的同名类不是一回事：IAM 是权限的事实来源，它查库解析；
 * Cairn 只是消费方，不查 IAM 的库或接口，只读令牌/会话内省时注入的
 * {@code PERM_*} authority。这样不会出现「第二个权限判定点」。
 *
 * <h2>两条放行规则（与 IAM 侧语义一致）</h2>
 *
 * <ul>
 *   <li><b>内置超管角色</b> {@code ROLE_super_admin}：IAM 里持有该角色的用户
 *       自动拥有全部权限（break-glass）。未审核的新码在 IAM 侧尚未展开为
 *       {@code PERM_*}，这里按角色放行，保证超管不会被自己的新码锁在门外。</li>
 *   <li><b>通配权限</b> {@code PERM_cairn.*}：只放行 {@code cairn.} 前缀的码。</li>
 * </ul>
 *
 * <h2>fail-closed 与 IAM 关闭</h2>
 *
 * <ul>
 *   <li>已认证但没有任何 {@code PERM_*} → 拒绝（false）。</li>
 *   <li>未认证/上下文为空 → 拒绝（false）；绝不会因为「读不到权限」而放行。</li>
 *   <li>{@code cairn.iam.enabled=false} → 一律放行（true）：IAM 关闭时不启用
 *       方法级权限拦截，保持旧的无登录配置台行为（此时方法安全本身也未开启）。</li>
 * </ul>
 *
 * <h2>权限变更的生效延迟</h2>
 *
 * <p>由内省缓存决定（默认 30 秒）。需要立即生效时清 Redis 里的令牌缓存。
 */
public class PermissionChecker {

    /** 内省器注入的 authority 前缀。见 {@code IamAuthorities}。 */
    private static final String PREFIX = "PERM_";
    /** IAM 内置超管角色码（不落权限表、拥有全部权限）。 */
    public static final String SUPER_ADMIN_ROLE = "super_admin";
    private static final String CAIRN_WILDCARD = PREFIX + "cairn.*";

    private final boolean iamEnabled;

    public PermissionChecker(boolean iamEnabled) {
        this.iamEnabled = iamEnabled;
    }

    /** 当前主体是否持有该权限码。 */
    public boolean has(String code) {
        if (!iamEnabled) {
            return true;
        }
        if (code == null || code.isBlank()) {
            return false;
        }
        Set<String> granted = current();
        if (granted.contains("ROLE_" + SUPER_ADMIN_ROLE)) {
            return true;
        }
        if (granted.contains(PREFIX + code)) {
            return true;
        }
        return code.startsWith("cairn.") && granted.contains(CAIRN_WILDCARD);
    }

    /** 任一即可。用于被多个页面共用的读接口——否则一个 403 会让整页空白。 */
    public boolean hasAny(String... codes) {
        if (!iamEnabled) {
            return true;
        }
        if (codes == null || codes.length == 0) {
            return false;
        }
        for (String code : codes) {
            if (has(code)) {
                return true;
            }
        }
        return false;
    }

    /** 当前主体的全部 {@code cairn.*} 权限码（不含前缀）。供接口返回「他能做什么」用。 */
    public Set<String> currentPermissions() {
        Set<String> out = new LinkedHashSet<>();
        for (String a : current()) {
            if (a.startsWith(PREFIX)) {
                out.add(a.substring(PREFIX.length()));
            }
        }
        return out;
    }

    public boolean isIamEnabled() {
        return iamEnabled;
    }

    private Set<String> current() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth.getAuthorities() == null) {
            return Set.of();
        }
        Set<String> out = new HashSet<>(auth.getAuthorities().size());
        for (GrantedAuthority a : auth.getAuthorities()) {
            out.add(a.getAuthority());
        }
        return out;
    }
}
