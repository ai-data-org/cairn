package com.liusongbo.cairn.web;

import com.liusongboyy.iam.client.IamIntrospector;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.DefaultOAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.core.OAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.server.resource.introspection.BadOpaqueTokenException;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * IAM 目录端点（阶段 4）：{@code /api/v1/iam/roles}、{@code /api/v1/iam/users}。
 *
 * <p>覆盖:
 * <ul>
 *   <li>需要 {@code cairn.action.policy.edit} 权限（缺权限 403，未认证 401）；</li>
 *   <li>IAM 目录可用 → 200 返回角色 / 用户列表；</li>
 *   <li>IAM 失败 → 503 {@code iam_unavailable}（不是空列表冒充「没有角色」）；</li>
 *   <li>IAM 关闭或缺少服务客户端密钥 → 200 {@code {enabled:false}}。</li>
 * </ul>
 */
@DisplayName("IAM 目录端点")
class IamDirectoryEndpointTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: dir_test
            datasets:
              - name: orders
                source: fact_orders
                primary_key: [order_id]
                fields:
                  - name: order_id
                    expression: {sql: order_id}
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
                metrics:
                  - name: revenue
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
            """;

    private HttpServer fakeIam;
    private CairnApplication.Running server;
    private HttpClient http;
    private StubIntrospector introspector;
    private volatile int rolesStatus = 200;
    private volatile int usersStatus = 200;
    private final AtomicReference<String> usersQuery = new AtomicReference<>();

    static final class StubIntrospector extends IamIntrospector {
        final Map<String, OAuth2AuthenticatedPrincipal> principals = new LinkedHashMap<>();

        StubIntrospector() {
            super("http://127.0.0.1:1", null, java.time.Duration.ofSeconds(1));
        }

        @Override
        public OAuth2AuthenticatedPrincipal introspect(String token) {
            OAuth2AuthenticatedPrincipal p = principals.get(token);
            if (p == null) {
                throw new BadOpaqueTokenException("令牌无效或已过期");
            }
            return p;
        }
    }

    @BeforeEach
    void start() throws Exception {
        fakeIam = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeIam.createContext("/oauth2/token", ex -> respond(ex, 200,
                "{\"access_token\":\"svc-token\",\"token_type\":\"Bearer\",\"expires_in\":300}"));
        fakeIam.createContext("/iam/policy/roles", ex -> {
            if (rolesStatus != 200) {
                ex.sendResponseHeaders(rolesStatus, -1);
                ex.close();
                return;
            }
            respond(ex, 200, """
                    {"items":[
                      {"code":"super_admin","name":"超级管理员","category":"ADMIN","enabled":true},
                      {"code":"分析师","name":"分析师","category":"DATA","enabled":true}
                    ]}
                    """);
        });
        fakeIam.createContext("/iam/policy/users", ex -> {
            usersQuery.set(ex.getRequestURI().getRawQuery());
            if (usersStatus != 200) {
                ex.sendResponseHeaders(usersStatus, -1);
                ex.close();
                return;
            }
            respond(ex, 200, """
                    {"items":[{"username":"alice","displayName":"Alice","status":"ACTIVE"}]}
                    """);
        });
        fakeIam.start();

        String baseUrl = "http://127.0.0.1:" + fakeIam.getAddress().getPort();
        System.setProperty("cairn.iam.base-url", baseUrl);
        System.setProperty("cairn.iam.service-client-id", "cairn-resource-server");
        System.setProperty("cairn.iam.service-client-secret", "secret");
        System.setProperty("cairn.iam.session-store", "memory");
        System.setProperty("cairn.iam.web-client-id", "cairn-app");
        System.setProperty("cairn.iam.web-client-secret", "bff-secret");
        try {
            introspector = new StubIntrospector();
            var h2 = new org.h2.jdbcx.JdbcDataSource();
            h2.setURL("jdbc:h2:mem:dir" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;MODE=MySQL");
            h2.setUser("sa");
            SemanticModel model = OssieLoader.load(new ByteArrayInputStream(
                    MODEL.getBytes(StandardCharsets.UTF_8)), "<dir>");
            server = CairnApplication.start(
                    CairnApplication.Config.ofModel(model, 0, Policies.open())
                            .dataSource(h2)
                            .iamEnabled(true)
                            .introspector(introspector));
        } finally {
            for (String k : List.of("cairn.iam.base-url", "cairn.iam.service-client-id",
                    "cairn.iam.service-client-secret", "cairn.iam.session-store",
                    "cairn.iam.web-client-id", "cairn.iam.web-client-secret")) {
                System.clearProperty(k);
            }
        }
        http = HttpClient.newHttpClient();
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop();
        }
        if (fakeIam != null) {
            fakeIam.stop(0);
        }
    }

    private void token(String tok, List<String> permissions) {
        List<GrantedAuthority> auth = new ArrayList<>();
        auth.add(new SimpleGrantedAuthority("ROLE_analyst"));
        for (String p : permissions) {
            auth.add(new SimpleGrantedAuthority("PERM_" + p));
        }
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("username", "u-" + tok);
        attrs.put("roles", List.of("analyst"));
        attrs.put("permissions", permissions);
        introspector.principals.put(tok, new DefaultOAuth2AuthenticatedPrincipal("u-" + tok, attrs, auth));
    }

    private HttpResponse<String> send(String path, String bearer) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .header("Accept", "application/json");
        if (bearer != null) {
            b.header("Authorization", "Bearer " + bearer);
        }
        return http.send(b.GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("无认证 → 401；无 cairn.action.policy.edit → 403 forbidden")
    void requiresPolicyEditPermission() throws Exception {
        token("viewer", List.of("cairn.page.policy"));

        assertThat(send("/api/v1/iam/roles", null).statusCode()).isEqualTo(401);
        var denied = send("/api/v1/iam/roles", "viewer");
        assertThat(denied.statusCode()).as("body=" + denied.body()).isEqualTo(403);
        assertThat(JSON.readTree(denied.body()).get("code").asText()).isEqualTo("forbidden");
        assertThat(send("/api/v1/iam/users", "viewer").statusCode()).isEqualTo(403);
    }

    @Test
    @DisplayName("有权限：角色与用户目录 200，返回列表与 enabled=true")
    void returnsDirectory() throws Exception {
        token("editor", List.of("cairn.page.policy", "cairn.action.policy.edit"));

        var roles = send("/api/v1/iam/roles", "editor");
        assertThat(roles.statusCode()).as("body=" + roles.body()).isEqualTo(200);
        var rolesData = JSON.readTree(roles.body()).get("data");
        assertThat(rolesData.get("enabled").asBoolean()).isTrue();
        assertThat(rolesData.get("roles").toString()).contains("super_admin", "分析师")
                .contains("\"category\":\"DATA\"");

        var users = send("/api/v1/iam/users?keyword=ali&limit=5", "editor");
        assertThat(users.statusCode()).as("body=" + users.body()).isEqualTo(200);
        var usersData = JSON.readTree(users.body()).get("data");
        assertThat(usersData.get("enabled").asBoolean()).isTrue();
        assertThat(usersData.get("users").get(0).get("username").asText()).isEqualTo("alice");
        assertThat(usersData.get("users").get(0).get("displayName").asText()).isEqualTo("Alice");
        assertThat(usersQuery.get()).contains("keyword=ali").contains("limit=5");
    }

    @Test
    @DisplayName("IAM 角色目录失败 → 503 iam_unavailable；用户目录失败同样 503")
    void iamFailureIs503() throws Exception {
        token("editor", List.of("cairn.page.policy", "cairn.action.policy.edit"));
        rolesStatus = 500;
        usersStatus = 403;

        var roles = send("/api/v1/iam/roles", "editor");
        assertThat(roles.statusCode()).as("body=" + roles.body()).isEqualTo(503);
        assertThat(JSON.readTree(roles.body()).get("code").asText()).isEqualTo("iam_unavailable");

        var users = send("/api/v1/iam/users", "editor");
        assertThat(users.statusCode()).as("body=" + users.body()).isEqualTo(503);
        assertThat(JSON.readTree(users.body()).get("code").asText()).isEqualTo("iam_unavailable");
    }

    @Test
    @DisplayName("IAM 关闭：端点仍是 200 且 {enabled:false}（前端据此回退纯文本输入）")
    void iamDisabledReturnsFlag() throws Exception {
        var h2 = new org.h2.jdbcx.JdbcDataSource();
        h2.setURL("jdbc:h2:mem:dirOff" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;MODE=MySQL");
        h2.setUser("sa");
        var off = CairnApplication.start(CairnApplication.Config.ofDataSource(h2, 0));
        try {
            var r = http.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + off.port() + "/api/v1/iam/roles"))
                    .header("Accept", "application/json").GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(r.statusCode()).as("body=" + r.body()).isEqualTo(200);
            var data = JSON.readTree(r.body()).get("data");
            assertThat(data.get("enabled").asBoolean()).isFalse();
            assertThat(data.get("roles").isArray()).isTrue();
            assertThat(data.get("roles").size()).isZero();
        } finally {
            off.stop();
        }
    }
}
