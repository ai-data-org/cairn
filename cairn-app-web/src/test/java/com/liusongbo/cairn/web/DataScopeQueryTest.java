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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * IAM 数据范围桥接的端到端校验（阶段 4）：{@code cairn.iam.data-sources} 配置后
 * {@code /compile} 先问 IAM；403 / 异常一律拒绝（403 scope_denied），
 * starts_with 范围会变成行级条件进入生成的 SQL。
 */
@DisplayName("IAM 数据范围 → 查询闸门")
class DataScopeQueryTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: scope_test
            datasets:
              - name: orders
                source: fact_orders
                primary_key: [order_id]
                fields:
                  - name: order_id
                    expression: {sql: order_id}
                  - name: org_code_path
                    expression: {sql: org_code_path}
                    datatype: String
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
    private volatile int scopeStatus = 200;
    private volatile String scopeBody = "{\"field\":\"org_code_path\",\"operator\":\"starts_with\","
            + "\"values\":[\"/HQ/华东/\",\"/HQ/华南/\"]}";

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
        fakeIam.createContext("/iam/data-scope", ex -> {
            if (scopeStatus != 200) {
                ex.sendResponseHeaders(scopeStatus, -1);
                ex.close();
                return;
            }
            respond(ex, 200, scopeBody);
        });
        fakeIam.start();

        System.setProperty("cairn.iam.base-url",
                "http://127.0.0.1:" + fakeIam.getAddress().getPort());
        System.setProperty("cairn.iam.service-client-id", "cairn-resource-server");
        System.setProperty("cairn.iam.service-client-secret", "secret");
        System.setProperty("cairn.iam.session-store", "memory");
        System.setProperty("cairn.iam.web-client-id", "cairn-app");
        System.setProperty("cairn.iam.web-client-secret", "bff-secret");
        System.setProperty("cairn.iam.data-sources.orders", "order.data.orgScope");
        try {
            introspector = new StubIntrospector();
            var h2 = new org.h2.jdbcx.JdbcDataSource();
            h2.setURL("jdbc:h2:mem:scope" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;MODE=MySQL");
            h2.setUser("sa");
            SemanticModel model = OssieLoader.load(new ByteArrayInputStream(
                    MODEL.getBytes(StandardCharsets.UTF_8)), "<scope>");
            server = CairnApplication.start(
                    CairnApplication.Config.ofModel(model, 0, Policies.open())
                            .dataSource(h2)
                            .iamEnabled(true)
                            .introspector(introspector));
        } finally {
            for (String k : List.of("cairn.iam.base-url", "cairn.iam.service-client-id",
                    "cairn.iam.service-client-secret", "cairn.iam.session-store",
                    "cairn.iam.web-client-id", "cairn.iam.web-client-secret",
                    "cairn.iam.data-sources.orders")) {
                System.clearProperty(k);
            }
        }
        http = HttpClient.newHttpClient();

        List<GrantedAuthority> auth = new ArrayList<>();
        auth.add(new SimpleGrantedAuthority("ROLE_analyst"));
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("username", "alice");
        attrs.put("roles", List.of("analyst"));
        introspector.principals.put("tok", new DefaultOAuth2AuthenticatedPrincipal("alice", attrs, auth));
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

    private HttpResponse<String> compile() throws Exception {
        var b = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + "/compile"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer tok")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"metrics\":[\"revenue\"],\"dialect\":\"mysql\"}",
                        StandardCharsets.UTF_8));
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("starts_with 范围进入生成的 SQL：LIKE ? ESCAPE '!' 且多组织成 OR")
    void startsWithScopeApplied() throws Exception {
        var r = compile();
        assertThat(r.statusCode()).as("body=" + r.body()).isEqualTo(200);
        var body = JSON.readTree(r.body());
        assertThat(body.get("sql").asText())
                .contains("org_code_path")
                .contains("LIKE ? ESCAPE '!'")
                .contains(" OR ");
        assertThat(body.get("params").toString())
                .contains("/HQ/华东/%").contains("/HQ/华南/%");
    }

    @Test
    @DisplayName("★ IAM 403（用户没有该维度）→ /compile 403 scope_denied，不返回 SQL")
    void forbiddenRejectsQuery() throws Exception {
        scopeStatus = 403;
        var r = compile();
        assertThat(r.statusCode()).as("body=" + r.body()).isEqualTo(403);
        var body = JSON.readTree(r.body());
        assertThat(body.get("code").asText()).isEqualTo("scope_denied");
        assertThat(body.has("sql")).isFalse();
        assertThat(body.get("message").asText()).contains("order.data.orgScope");
    }

    @Test
    @DisplayName("★ IAM 500 → 同样 403 scope_denied（fail-closed，不是降级放行）")
    void unavailableRejectsQuery() throws Exception {
        scopeStatus = 500;
        var r = compile();
        assertThat(r.statusCode()).as("body=" + r.body()).isEqualTo(403);
        assertThat(JSON.readTree(r.body()).get("code").asText()).isEqualTo("scope_denied");
    }
}
