package com.liusongbo.cairn.web.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link PermissionChecker}：{@code @perm.has} 的判定规则。
 */
@DisplayName("PermissionChecker 权限判定")
class PermissionCheckerTest {

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private static void auth(String... authorities) {
        var list = java.util.Arrays.stream(authorities)
                .map(SimpleGrantedAuthority::new).toList();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("alice", "n/a", list));
    }

    @Test
    @DisplayName("IAM 关闭：一律放行（不启用功能权限拦截）")
    void iamDisabledAllowsAll() {
        var checker = new PermissionChecker(false);
        SecurityContextHolder.clearContext();
        assertThat(checker.has("cairn.action.policy.edit")).isTrue();
        assertThat(checker.hasAny("cairn.page.models", "cairn.page.policy")).isTrue();
    }

    @Test
    @DisplayName("IAM 开启 + 未认证/空权限：fail-closed 拒绝")
    void iamEnabledFailClosed() {
        var checker = new PermissionChecker(true);
        SecurityContextHolder.clearContext();
        assertThat(checker.has("cairn.page.models")).isFalse();
        assertThat(checker.hasAny("cairn.page.models", "cairn.page.policy")).isFalse();

        SecurityContextHolder.getContext().setAuthentication(
                new AnonymousAuthenticationToken("key", "anonymous",
                        List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))));
        assertThat(checker.has("cairn.page.models")).isFalse();

        auth();
        assertThat(checker.has("cairn.page.models")).isFalse();
    }

    @Test
    @DisplayName("持有 PERM_ 权限码才放行；不相关权限码不放行")
    void hasMatchesExactPermission() {
        var checker = new PermissionChecker(true);
        auth("PERM_cairn.page.models", "PERM_cairn.action.model.edit");
        assertThat(checker.has("cairn.page.models")).isTrue();
        assertThat(checker.has("cairn.action.model.edit")).isTrue();
        assertThat(checker.has("cairn.action.policy.edit")).isFalse();
        assertThat(checker.has("")).isFalse();
        assertThat(checker.has(null)).isFalse();
    }

    @Test
    @DisplayName("hasAny：任一命中即可")
    void hasAny() {
        var checker = new PermissionChecker(true);
        auth("PERM_cairn.page.models");
        assertThat(checker.hasAny("cairn.page.ontologies", "cairn.page.models")).isTrue();
        assertThat(checker.hasAny("cairn.page.ontologies", "cairn.page.lineage")).isFalse();
        assertThat(checker.hasAny()).isFalse();
    }

    @Test
    @DisplayName("内置超管角色 super_admin：自动拥有全部权限（含未审核的新码）")
    void superAdminRoleBypasses() {
        var checker = new PermissionChecker(true);
        auth("ROLE_super_admin");
        assertThat(checker.has("cairn.action.policy.edit")).isTrue();
        assertThat(checker.has("cairn.anything.new")).isTrue();
    }

    @Test
    @DisplayName("cairn.* 通配权限：只放行 cairn. 前缀，不放行别的应用")
    void wildcardOnlyCoversCairn() {
        var checker = new PermissionChecker(true);
        auth("PERM_cairn.*");
        assertThat(checker.has("cairn.action.policy.edit")).isTrue();
        assertThat(checker.has("iam.users")).isFalse();
    }

    @Test
    @DisplayName("currentPermissions 返回去掉 PERM_ 前缀的权限码")
    void currentPermissions() {
        var checker = new PermissionChecker(true);
        auth("PERM_cairn.page.models", "ROLE_analyst", "SCOPE_iam.principal");
        assertThat(checker.currentPermissions()).containsExactly("cairn.page.models");
        assertThat(checker.isIamEnabled()).isTrue();
        assertThat(new PermissionChecker(false).isIamEnabled()).isFalse();
    }
}
