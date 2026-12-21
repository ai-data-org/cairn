package com.liusongbo.cairn.web.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.web.csrf.CsrfException;

import static org.assertj.core.api.Assertions.assertThat;

/** 安全层 JSON 错误输出（401/403/503 与 API/页面分流）的单元测试。 */
@DisplayName("CairnSecurityJson")
class CairnSecurityJsonTest {

    private static MockHttpServletRequest req(String uri) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", uri);
        r.setRequestURI(uri);
        return r;
    }

    @Test
    @DisplayName("API 路径（/api、/bff/me、/compile、Accept: application/json）判定为 API 请求")
    void apiRequestDetection() {
        assertThat(CairnSecurityJson.isApiRequest(req("/api/v1/models"))).isTrue();
        assertThat(CairnSecurityJson.isApiRequest(req("/bff/me"))).isTrue();
        assertThat(CairnSecurityJson.isApiRequest(req("/compile"))).isTrue();
        assertThat(CairnSecurityJson.isApiRequest(req("/query"))).isTrue();
        assertThat(CairnSecurityJson.isApiRequest(req("/models"))).isTrue();

        var page = req("/console/models");
        page.addHeader("Accept", "text/html");
        assertThat(CairnSecurityJson.isApiRequest(page)).isFalse();

        var xhr = req("/something");
        xhr.addHeader("X-Requested-With", "XMLHttpRequest");
        assertThat(CairnSecurityJson.isApiRequest(xhr)).isTrue();

        var jsonAccept = req("/something");
        jsonAccept.addHeader("Accept", "application/json");
        assertThat(CairnSecurityJson.isApiRequest(jsonAccept)).isTrue();
    }

    @Test
    @DisplayName("API 未认证 → 401 JSON 封套；contextPath 前缀会被剥掉")
    void entryPointApi401() throws Exception {
        var request = req("/cairn/api/v1/models");
        request.setContextPath("/cairn");
        var response = new MockHttpServletResponse();
        new CairnSecurityJson.EntryPoint().commence(request, response,
                new InsufficientAuthenticationException("no auth"));
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentType()).startsWith("application/json");
        assertThat(response.getContentAsString()).contains("\"code\":\"unauthenticated\"");
    }

    @Test
    @DisplayName("API + 内省不可用 → 503 iam_unavailable")
    void entryPointIamUnavailable() throws Exception {
        var response = new MockHttpServletResponse();
        var ex = new InsufficientAuthenticationException("x",
                new OAuth2AuthenticationException(new OAuth2Error("introspection_unavailable", "d", null)));
        new CairnSecurityJson.EntryPoint().commence(req("/api/v1/models"), response, ex);
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getContentAsString()).contains("\"code\":\"iam_unavailable\"");
    }

    @Test
    @DisplayName("AuthenticationServiceException 也按 IAM 不可用映射为 503")
    void bearerEntryPointServiceException() throws Exception {
        var response = new MockHttpServletResponse();
        new CairnSecurityJson.BearerEntryPoint().commence(req("/query"), response,
                new AuthenticationServiceException("down"));
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getContentAsString()).contains("\"code\":\"iam_unavailable\"");
    }

    @Test
    @DisplayName("Bearer 无效令牌 → 401 unauthenticated（始终 JSON，不重定向）")
    void bearerEntryPoint401() throws Exception {
        var response = new MockHttpServletResponse();
        new CairnSecurityJson.BearerEntryPoint().commence(req("/console/models"), response,
                new BadCredentialsException("bad"));
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("\"code\":\"unauthenticated\"");
    }

    @Test
    @DisplayName("页面导航未认证 → 302 到 /bff/login，由 LoginUrlAuthenticationEntryPoint 处理")
    void entryPointPageRedirects() throws Exception {
        var request = req("/console/models");
        request.addHeader("Accept", "text/html");
        request.setServerName("127.0.0.1");
        request.setServerPort(18090);
        var response = new MockHttpServletResponse();
        new CairnSecurityJson.EntryPoint().commence(request, response,
                new InsufficientAuthenticationException("no auth"));
        assertThat(response.getStatus()).isEqualTo(302);
        assertThat(response.getRedirectedUrl()).contains("/bff/login");
    }

    @Test
    @DisplayName("AccessDeniedHandler：CSRF 异常 → 403 csrf；其它 → 403 forbidden")
    void deniedHandler() throws Exception {
        var r1 = new MockHttpServletResponse();
        new CairnSecurityJson.Denied().handle(req("/api/v1/models"), r1,
                new CsrfException("bad csrf"));
        assertThat(r1.getStatus()).isEqualTo(403);
        assertThat(r1.getContentAsString()).contains("\"code\":\"csrf\"");

        var r2 = new MockHttpServletResponse();
        new CairnSecurityJson.Denied().handle(req("/api/v1/models"), r2,
                new AccessDeniedException("no"));
        assertThat(r2.getStatus()).isEqualTo(403);
        assertThat(r2.getContentAsString()).contains("\"code\":\"forbidden\"");
    }

    @Test
    @DisplayName("isIamUnavailable：识别 introspection_unavailable / AuthenticationServiceException，其它为 false")
    void iamUnavailableDetection() {
        assertThat(CairnSecurityJson.isIamUnavailable(new InsufficientAuthenticationException("x",
                new OAuth2AuthenticationException(new OAuth2Error("introspection_unavailable", "d", null))))).isTrue();
        assertThat(CairnSecurityJson.isIamUnavailable(new AuthenticationServiceException("down"))).isTrue();
        assertThat(CairnSecurityJson.isIamUnavailable(new BadCredentialsException("bad"))).isFalse();
        assertThat(CairnSecurityJson.isIamUnavailable(null)).isFalse();
    }

    @Test
    @DisplayName("IamPrincipalMapper：匿名/空属性/缺 username 时 fail-closed 为匿名；非 OAuth2 主体按名字映射")
    void principalMapperEdgeCases() {
        assertThat(IamPrincipalMapper.fromAttributes(null)).isEqualTo(com.liusongbo.cairn.spec.auth.Principal.anonymous());
        assertThat(IamPrincipalMapper.fromAttributes(java.util.Map.of()))
                .isEqualTo(com.liusongbo.cairn.spec.auth.Principal.anonymous());
        // 缺 username 但有 sub → 用 sub
        var sub = IamPrincipalMapper.fromAttributes(java.util.Map.of("sub", "u-9", "roles", java.util.List.of("r1")));
        assertThat(sub.userId()).isEqualTo("u-9");
        assertThat(sub.roles()).containsExactly("r1");
        // preferred_username 兜底
        var pref = IamPrincipalMapper.fromAttributes(java.util.Map.of("preferred_username", "p1"));
        assertThat(pref.userId()).isEqualTo("p1");
        // roles 是逗号字符串也能解析；org 字段缺失时不写 key
        var strRoles = IamPrincipalMapper.fromAttributes(java.util.Map.of(
                "username", "u", "roles", "a, b ,", "orgPaths", java.util.List.of("/1", "/2")));
        assertThat(strRoles.roles()).containsExactlyInAnyOrder("a", "b");
        assertThat(strRoles.attrs()).containsEntry("org_paths", "/1,/2")
                .doesNotContainKey("org_code");
        // fallbackUser 用于空属性
        assertThat(IamPrincipalMapper.fromAttributes(java.util.Map.of(), "fallback").userId())
                .isEqualTo("fallback");
        assertThat(IamPrincipalMapper.fromAttributes(java.util.Map.of(), null))
                .isEqualTo(com.liusongbo.cairn.spec.auth.Principal.anonymous());
        // 非 OAuth2 主体（名字非空）也能映射
        var auth = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                "plain-user", "n/a", java.util.List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_x")));
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(auth);
        try {
            var p = IamPrincipalMapper.current();
            assertThat(p.userId()).isEqualTo("plain-user");
            assertThat(p.roles()).containsExactly("x");
            assertThat(IamPrincipalMapper.currentDisplayName()).isEqualTo("plain-user");
            assertThat(IamPrincipalMapper.currentAttributes()).isEmpty();
            assertThat(IamPrincipalMapper.currentPermissions()).isEmpty();
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
        // UserDetails 主体
        var ud = new org.springframework.security.core.userdetails.User("ud-user", "pw",
                java.util.List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_y"),
                        new org.springframework.security.core.authority.SimpleGrantedAuthority("PERM_p1")));
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(ud, "pw", ud.getAuthorities()));
        try {
            var p = IamPrincipalMapper.current();
            assertThat(p.userId()).isEqualTo("ud-user");
            assertThat(p.roles()).containsExactly("y");
            assertThat(IamPrincipalMapper.currentPermissions()).containsExactly("p1");
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
        // 匿名上下文 → anonymous
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.AnonymousAuthenticationToken("k", "anon",
                        java.util.List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ANONYMOUS"))));
        try {
            assertThat(IamPrincipalMapper.current())
                    .isEqualTo(com.liusongbo.cairn.spec.auth.Principal.anonymous());
            assertThat(CairnIamSupport.isAuthenticated()).isFalse();
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }
}
