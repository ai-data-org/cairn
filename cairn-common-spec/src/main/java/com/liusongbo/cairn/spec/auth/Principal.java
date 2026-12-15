package com.liusongbo.cairn.spec.auth;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 谁在查。权限判定的主体。
 *
 * <h2>为什么 attrs 是 Map 而不是具体字段</h2>
 *
 * <p>行级策略要按业务属性过滤（{@code region}、{@code tenant_id}、{@code branch}），
 * 而这些属性因组织而异。写死在类型里等于假设所有接入方都有相同的组织维度。
 *
 * <p>代价是拼写错误在编译期发现不了 —— 所以 {@link RowScope} 的解析
 * 在拼错时要给出明确诊断，而不是静默变成一个永远不成立的过滤条件。
 *
 * @param userId 主体标识。用于审计，不参与判定
 * @param roles  角色集合。对象级权限通常按角色授予
 * @param attrs  业务属性。行级权限按属性匹配
 */
public record Principal(
        String userId,
        Set<String> roles,
        Map<String, String> attrs
) {

    public Principal {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId 不能为空");
        }
        roles = roles == null ? Set.of() : Set.copyOf(roles);
        attrs = attrs == null ? Map.of() : Map.copyOf(attrs);
    }

    /**
     * 匿名主体。**不表示「有全部权限」** —— 它与其他主体一样受策略约束，
     * 只是没有任何角色与属性。用 {@link DenyAllPolicy} 时等价于谁都不能查。
     */
    public static Principal anonymous() {
        return new Principal("<anonymous>", Set.of(), Map.of());
    }

    public boolean hasRole(String role) {
        return roles.contains(role);
    }

    public String attr(String key) {
        return attrs.get(key);
    }
}
