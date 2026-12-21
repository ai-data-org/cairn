package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.web.config.TestDataSources;
import com.liusongbo.cairn.web.config.TestDb;
import com.liusongbo.cairn.web.dto.TryRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.DefaultOAuth2AuthenticatedPrincipal;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** CatalogService.tryQuery 在 IAM 开关两种模式下的身份来源。 */
@DisplayName("CatalogService 试查的身份来源")
class CatalogServiceIamTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private CatalogService service(javax.sql.DataSource ds, boolean iamEnabled) {
        var models = TestDb.mapper(ds, com.liusongbo.cairn.web.mapper.CairnModelMapper.class);
        var versions = TestDb.mapper(ds, com.liusongbo.cairn.web.mapper.CairnModelVersionMapper.class);
        var query = new CairnQueryService(name -> java.util.Optional.empty(), Policies.open(),
                com.liusongbo.cairn.ontology.Ontology.empty(), null,
                com.liusongbo.cairn.web.audit.AuditSink.noop(), SqlDialect.POSTGRESQL);
        return new CatalogService(models, versions, query, iamEnabled);
    }

    private static ObjectNode query() {
        ObjectNode q = JsonNodeFactory.instance.objectNode();
        q.put("model", "m");
        q.putArray("metrics").add("revenue");
        return q;
    }

    @Test
    @DisplayName("IAM 关闭：沿用请求体里的 user/roles/attrs")
    void legacyModeUsesRequestBody() throws Exception {
        var ds = TestDataSources.h2("catalogIamOff");
        TestDb.initSchema(ds);
        var svc = service(ds, false);
        var req = new TryRequest("alice", List.of("sales"), Map.of("region", "华东"), query());
        SecurityContextHolder.clearContext();
        var out = svc.tryQuery(req);
        assertThat(out.get("asUser")).isEqualTo("alice");
        assertThat(out.get("asRoles").toString()).contains("sales");
    }

    @Test
    @DisplayName("IAM 开启：忽略请求体自填身份，强制使用已认证主体")
    void iamModeUsesAuthenticatedPrincipal() throws Exception {
        var ds = TestDataSources.h2("catalogIamOn");
        TestDb.initSchema(ds);
        var svc = service(ds, true);
        Map<String, Object> attrs = Map.of(
                "username", "bob", "roles", List.of("analyst"),
                "orgCodePath", "/HQ/east", "permissions", List.of("cairn.page.models"));
        var principal = new DefaultOAuth2AuthenticatedPrincipal("bob", attrs,
                List.of(new SimpleGrantedAuthority("ROLE_analyst")));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, "n/a",
                        principal.getAuthorities()));
        try {
            var req = new TryRequest("hacker", List.of("admin"), Map.of("region", "华北"), query());
            var out = svc.tryQuery(req);
            assertThat(out.get("asUser")).isEqualTo("bob");
            assertThat(out.get("asRoles").toString()).contains("analyst").doesNotContain("admin");
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    @DisplayName("IAM 开启但无认证主体：匿名（无角色），不采信请求体")
    void iamModeWithoutAuthIsAnonymous() throws Exception {
        var ds = TestDataSources.h2("catalogIamAnon");
        TestDb.initSchema(ds);
        var svc = service(ds, true);
        SecurityContextHolder.clearContext();
        var req = new TryRequest("hacker", List.of("admin"), Map.of(), query());
        var out = svc.tryQuery(req);
        assertThat(out.get("asUser")).isEqualTo("<anonymous>");
        assertThat(out.get("asRoles").toString()).doesNotContain("admin");
    }
}
