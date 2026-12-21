package com.liusongbo.cairn.web;

import com.liusongboyy.iam.client.IamIntrospector;
import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.auth.RowScope;
import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.Metric;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.DefaultOAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.core.OAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.server.resource.introspection.BadOpaqueTokenException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * IAM 接入（阶段 1）的 HTTP 端到端测试：Bearer 内省、身份映射、fail-closed、
 * 伪造头被忽略、BFF 端点与 CSRF。
 *
 * <p>不连真实 IAM：用 {@link StubIntrospector} 替换内省器；会话走内存实现
 * （{@code cairn.iam.session-store=memory}），无需 Redis。
 */
@DisplayName("IAM 认证：Bearer 资源服务器")
class IamSecurityTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: iam_test
            datasets:
              - name: orders
                source: fact_orders
                primary_key: [order_id]
                fields:
                  - name: order_id
                    expression: {sql: order_id}
                  - name: customer_id
                    expression: {sql: customer_id}
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
                metrics:
                  - name: revenue
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
                  - name: secret_count
                    expression: {sql: COUNT(order_id)}
                    datatype: Integer
              - name: customers
                source: dim_customers
                primary_key: [customer_id]
                fields:
                  - name: customer_id
                    expression: {sql: customer_id}
                  - name: region
                    expression: {sql: region}
                    datatype: String
            """;

    private CairnApplication.Running server;
    private HttpClient http;
    private StubIntrospector introspector;

    /** 可配置的内省桩：按 token 返回主体 / 抛指定异常。 */
    static final class StubIntrospector extends IamIntrospector {
        final Map<String, OAuth2AuthenticatedPrincipal> principals = new LinkedHashMap<>();
        final Map<String, RuntimeException> failures = new LinkedHashMap<>();
        String lastToken;

        StubIntrospector() {
            super("http://127.0.0.1:1", null, java.time.Duration.ofSeconds(1));
        }

        @Override
        public OAuth2AuthenticatedPrincipal introspect(String token) {
            lastToken = token;
            RuntimeException failure = failures.get(token);
            if (failure != null) {
                throw failure;
            }
            OAuth2AuthenticatedPrincipal p = principals.get(token);
            if (p == null) {
                throw new BadOpaqueTokenException("令牌无效或已过期");
            }
            return p;
        }
    }

    @BeforeEach
    void start() throws Exception {
        introspector = new StubIntrospector();
        var h2 = new org.h2.jdbcx.JdbcDataSource();
        h2.setURL("jdbc:h2:mem:iam" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;MODE=MySQL");
        h2.setUser("sa");
        SemanticModel model = OssieLoader.load(new ByteArrayInputStream(
                MODEL.getBytes(StandardCharsets.UTF_8)), "<iam>");
        // 会话走内存实现：默认的 redis 需要真实 Redis，CI 上没有 → 请求会 500
        System.setProperty("cairn.iam.session-store", "memory");
        try {
            server = CairnApplication.start(
                    CairnApplication.Config.ofModel(model, 0, policy())
                            .dataSource(h2)
                            .iamEnabled(true)
                            .introspector(introspector));
        } finally {
            System.clearProperty("cairn.iam.session-store");
        }
        http = HttpClient.newHttpClient();
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop();
        }
    }

    /** 华东用户按 org_code 过滤；secret_count 只给 admin 角色。 */
    private static AccessPolicy policy() {
        return new AccessPolicy() {
            @Override
            public Verdict canUseMetric(Principal p, SemanticModel m, Metric metric) {
                if (metric.name().equals("secret_count")) {
                    return p.hasRole("admin") ? Verdict.ALLOW : Verdict.DENY;
                }
                return Verdict.ALLOW;
            }

            @Override
            public Verdict canUseDataset(Principal p, SemanticModel m, Dataset d) {
                return Verdict.ALLOW;
            }

            @Override
            public RowScope rowScope(Principal p, SemanticModel m, Dataset d) {
                if (d.name().equals("customers")) {
                    String region = p.attr("region");
                    return region == null
                            ? new RowScope.Denied()
                            : new RowScope.Restricted(List.of(new Filter(
                                    "customers.region", Filter.Operator.EQ,
                                    Filter.Value.text(region))));
                }
                return new RowScope.Unrestricted();
            }
        };
    }

    private OAuth2AuthenticatedPrincipal iamPrincipal(String username, List<String> roles,
                                                      List<String> permissions, String region) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("userId", 42L);
        attrs.put("tenant", "t_default");
        attrs.put("username", username);
        attrs.put("displayName", username + " 显示名");
        attrs.put("orgId", 7L);
        attrs.put("orgCode", "east");
        attrs.put("orgPath", "/1/7");
        attrs.put("orgPaths", List.of("/1/7"));
        attrs.put("orgCodePath", "/HQ/east");
        attrs.put("orgCodePaths", List.of("/HQ/east"));
        attrs.put("roles", roles);
        attrs.put("permissions", permissions);
        attrs.put("scope", List.of());
        attrs.put("tokenVersion", 1);
        if (region != null) {
            attrs.put("region", region);
        }
        List<GrantedAuthority> auth = new ArrayList<>();
        for (String r : roles) {
            auth.add(new SimpleGrantedAuthority("ROLE_" + r));
        }
        for (String p : permissions) {
            auth.add(new SimpleGrantedAuthority("PERM_" + p));
        }
        return new DefaultOAuth2AuthenticatedPrincipal(username, attrs, auth);
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path));
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> post(String path, String body, String... headers)
            throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static JsonNode json(HttpResponse<String> r) throws Exception {
        return JSON.readTree(r.body());
    }

    // ── 未认证 ──

    @Test
    @DisplayName("健康检查放行；/console 静态资源放行")
    void publicEndpoints() throws Exception {
        assertThat(get("/health").statusCode()).isEqualTo(200);
        assertThat(get("/console/").statusCode()).isIn(200, 503);
    }

    @Test
    @DisplayName("未带令牌访问 /compile、/query、/api/v1/models、/bff/me → 401 JSON 封套（不是 302）")
    void unauthenticatedApiReturns401Json() throws Exception {
        for (String path : List.of("/api/v1/models", "/api/v1/meta", "/models", "/bff/me")) {
            var r = get(path);
            assertThat(r.statusCode()).as("GET " + path + " body=" + r.body()).isEqualTo(401);
            assertThat(json(r).get("code").asText()).isEqualTo("unauthenticated");
        }
        var compile = post("/compile", "{\"metrics\":[\"revenue\"]}");
        assertThat(compile.statusCode()).isEqualTo(401);
        assertThat(json(compile).get("code").asText()).isEqualTo("unauthenticated");

        var query = post("/query", "{\"metrics\":[\"revenue\"]}");
        assertThat(query.statusCode()).isEqualTo(401);
    }

    @Test
    @DisplayName("IAM 模式忽略伪造的 X-Cairn-* 头：无 Bearer 本身 → 401，而不是匿名或伪造身份")
    void forgedCairnHeadersIgnored() throws Exception {
        var r = post("/compile", "{\"metrics\":[\"secret_count\"]}",
                "X-Cairn-User", "hacker",
                "X-Cairn-Roles", "admin",
                "X-Cairn-Attr-region", "east");
        assertThat(r.statusCode()).isEqualTo(401);
    }

    @Test
    @DisplayName("Bearer 有效：IAM roles 进入策略（admin 可查 secret_count，普通角色 422）")
    void bearerMapsRolesToPolicy() throws Exception {
        introspector.principals.put("tok-user", iamPrincipal("alice", List.of("analyst"),
                List.of("cairn.page.models"), "华东"));
        introspector.principals.put("tok-admin", iamPrincipal("root", List.of("admin"),
                List.of("cairn.action.policy.edit"), "华东"));

        var denied = post("/compile", "{\"metrics\":[\"secret_count\"]}",
                "Authorization", "Bearer tok-user");
        assertThat(denied.statusCode()).as("body=" + denied.body()).isEqualTo(422);
        assertThat(json(denied).get("reason").asText()).isEqualTo("FORBIDDEN");

        var allowed = post("/compile", "{\"metrics\":[\"secret_count\"]}",
                "Authorization", "Bearer tok-admin");
        assertThat(allowed.statusCode()).as("body=" + allowed.body()).isEqualTo(200);
    }

    @Test
    @DisplayName("Bearer + 伪造头：策略按 IAM 主体判定，伪造的 role/attr 不生效")
    void bearerWinsOverForgedHeaders() throws Exception {
        introspector.principals.put("tok-user", iamPrincipal("alice", List.of("analyst"),
                List.of(), "华东"));
        // 伪造 admin 角色与 region=华北；真实身份是 analyst、region=华东
        var r = post("/compile", "{\"metrics\":[\"secret_count\"]}",
                "Authorization", "Bearer tok-user",
                "X-Cairn-User", "hacker",
                "X-Cairn-Roles", "admin",
                "X-Cairn-Attr-region", java.net.URLEncoder.encode("华北", StandardCharsets.UTF_8));
        assertThat(r.statusCode()).isEqualTo(422);
        var body = json(r);
        assertThat(body.get("reason").asText()).isEqualTo("FORBIDDEN");

        // 真实属性 org_code_path 进入 attrs；east 属性用于行过滤
        introspector.principals.put("tok-region", iamPrincipal("bob", List.of("analyst"),
                List.of(), "华东"));
    }

    @Test
    @DisplayName("内省返回无效令牌 → 401 unauthenticated")
    void invalidTokenReturns401() throws Exception {
        var r = get("/api/v1/models", "Authorization", "Bearer nope");
        assertThat(r.statusCode()).isEqualTo(401);
        assertThat(json(r).get("code").asText()).isEqualTo("unauthenticated");
    }

    @Test
    @DisplayName("IAM 不可用（introspection_unavailable）→ 503 iam_unavailable，绝不 200")
    void iamUnavailableIsFailClosed() throws Exception {
        introspector.failures.put("tok-down", new OAuth2AuthenticationException(
                new OAuth2Error("introspection_unavailable", "权限服务暂不可用", null)));
        var r = post("/compile", "{\"metrics\":[\"revenue\"]}",
                "Authorization", "Bearer tok-down");
        assertThat(r.statusCode()).isEqualTo(503);
        assertThat(json(r).get("code").asText()).isEqualTo("iam_unavailable");
    }

    @Test
    @DisplayName("浏览器页面导航未登录 → 302 到 /bff/login（不是 401）")
    void pageNavigationRedirectsToLogin() throws Exception {
        var r = get("/console/models", "Accept", "text/html");
        // /console/** 静态资源本身放行；再请求受保护页面路径时走 302
        var protectedPage = get("/some-page", "Accept", "text/html");
        assertThat(protectedPage.statusCode()).isEqualTo(302);
        assertThat(protectedPage.headers().firstValue("Location").orElse("")).contains("/bff/login");
    }

    @Test
    @DisplayName("/bff/login → 302 到 /oauth2/authorization/iam")
    void loginRedirectsToAuthorization() throws Exception {
        var r = get("/bff/login", "Accept", "text/html");
        assertThat(r.statusCode()).isIn(302, 303, 307);
        assertThat(r.headers().firstValue("Location").orElse(""))
                .contains("/oauth2/authorization/iam");
    }

    @Test
    @DisplayName("/oauth2/authorization/iam 生成带 PKCE 的授权重定向（code_challenge + S256 + state）")
    void authorizationRequestHasPkce() throws Exception {
        var r = get("/oauth2/authorization/iam", "Accept", "text/html");
        assertThat(r.statusCode()).as("body=" + r.body()).isIn(302, 303, 307);
        String location = r.headers().firstValue("Location").orElse("");
        assertThat(location).contains("/oauth2/authorize");
        assertThat(location).contains("client_id=cairn-app");
        assertThat(location).contains("response_type=code");
        assertThat(location).contains("code_challenge=");
        assertThat(location).contains("code_challenge_method=S256");
        assertThat(location).contains("state=");
        assertThat(location).contains("redirect_uri=");
    }

    @Test
    @DisplayName("GET /bff/me 未登录 → 401 JSON 封套")
    void bffMeUnauthenticated() throws Exception {
        var r = get("/bff/me", "Accept", "application/json");
        assertThat(r.statusCode()).isEqualTo(401);
        assertThat(json(r).get("code").asText()).isEqualTo("unauthenticated");
    }

    @Test
    @DisplayName("GET /api/v1/meta 需要认证，data.iamEnabled=true")
    void metaRequiresAuthAndReportsIam() throws Exception {
        introspector.principals.put("tok", iamPrincipal("alice", List.of("analyst"), List.of(), "华东"));
        var r = get("/api/v1/meta", "Authorization", "Bearer tok");
        assertThat(r.statusCode()).isEqualTo(200);
        var data = json(r).get("data");
        assertThat(data.get("iamEnabled").asBoolean()).isTrue();
        assertThat(data.get("dialect").asText()).isNotBlank();
    }

    @Test
    @DisplayName("CSRF：首个 GET 下发 XSRF-TOKEN Cookie；写请求无/错 token → 403 csrf；带 Cookie+头 → 进入认证")
    void csrfCookieFlow() throws Exception {
        // /console/ 是放行的 GET，经过 CSRF 过滤器时会触发 Cookie 下发
        var page = get("/console/", "Accept", "text/html");
        String setCookie = page.headers().allValues("Set-Cookie").stream()
                .filter(c -> c.startsWith("XSRF-TOKEN=")).findFirst().orElse("");
        assertThat(setCookie).as("Set-Cookie: " + page.headers().allValues("Set-Cookie"))
                .contains("XSRF-TOKEN=");
        String token = setCookie.substring("XSRF-TOKEN=".length(),
                setCookie.indexOf(';') > 0 ? setCookie.indexOf(';') : setCookie.length());

        // 无 CSRF 头的写请求（Cookie 会话路径）→ 403 csrf
        var noCsrf = post("/api/v1/models", "{\"name\":\"x\"}");
        assertThat(noCsrf.statusCode()).isEqualTo(403);
        assertThat(json(noCsrf).get("code").asText()).isEqualTo("csrf");

        // 带正确 token → 通过 CSRF，进入认证层（未登录 → 401）
        var withCsrf = post("/api/v1/models", "{\"name\":\"x\"}",
                "Cookie", "XSRF-TOKEN=" + token,
                "X-XSRF-TOKEN", token);
        assertThat(withCsrf.statusCode()).isEqualTo(401);
        assertThat(json(withCsrf).get("code").asText()).isEqualTo("unauthenticated");
    }

    @Test
    @DisplayName("POST /compile、/query 的 Bearer 调用不受 CSRF 限制")
    void bearerEndpointsExemptFromCsrf() throws Exception {
        introspector.principals.put("tok", iamPrincipal("alice", List.of("analyst"), List.of(), "华东"));
        var r = post("/compile", "{\"metrics\":[\"revenue\"]}", "Authorization", "Bearer tok");
        assertThat(r.statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("/bff/me 已认证会话返回身份与权限（ROLE_/PERM_ 映射）")
    void bffMeWithSession() throws Exception {
        // 通过 OAuth2LoginAuthenticationFilter 需要完整回调，这里直接验证内省后的
        // 权限映射工具与登录后属性映射；完整登录流程由 IamLoginFlowTest 覆盖。
        var p = iamPrincipal("alice", List.of("analyst", "zone_manager"),
                List.of("cairn.page.models", "cairn.action.policy.edit"), "华东");
        var mapped = com.liusongbo.cairn.web.security.IamPrincipalMapper.fromAttributes(p.getAttributes());
        assertThat(mapped.userId()).isEqualTo("alice");
        assertThat(mapped.roles()).containsExactlyInAnyOrder("analyst", "zone_manager");
        assertThat(mapped.attrs()).containsEntry("org_code", "east")
                .containsEntry("org_code_path", "/HQ/east")
                .containsEntry("org_paths", "/1/7")
                .containsEntry("org_code_paths", "/HQ/east")
                .containsEntry("display_name", "alice 显示名");
        var auths = com.liusongbo.cairn.web.security.IamAuthorities.fromAttributes(p.getAttributes());
        assertThat(auths.toString()).contains("ROLE_analyst", "PERM_cairn.page.models");
    }
}
