package com.liusongbo.cairn.web;

import com.liusongbo.cairn.mcp.CairnMcpJson;
import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.auth.RowScope;
import com.liusongboyy.iam.client.IamIntrospector;
import com.liusongbo.cairn.spec.model.Metric;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.DefaultOAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.core.OAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.server.resource.introspection.BadOpaqueTokenException;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MCP HTTP/SSE 在 IAM 模式下的认证与身份：未认证 401、Bearer 身份进入策略、
 * 伪造的 {@code X-Cairn-*} 头被忽略（与 /compile、/query 同一条纪律）。
 */
@DisplayName("MCP HTTP/SSE：IAM 认证")
class McpHttpIamTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: mcp_iam_test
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
                  - name: secret_count
                    expression: {sql: COUNT(order_id)}
                    datatype: Integer
            """;

    private CairnApplication.Running server;
    private HttpClient http;
    private StubIntrospector introspector;

    static final class StubIntrospector extends IamIntrospector {
        final Map<String, OAuth2AuthenticatedPrincipal> principals = new LinkedHashMap<>();

        StubIntrospector() {
            super("http://127.0.0.1:1", null, Duration.ofSeconds(1));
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
        introspector = new StubIntrospector();
        var h2 = new org.h2.jdbcx.JdbcDataSource();
        h2.setURL("jdbc:h2:mem:mcpiam" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;MODE=MySQL");
        h2.setUser("sa");
        SemanticModel model = OssieLoader.load(new ByteArrayInputStream(
                MODEL.getBytes(StandardCharsets.UTF_8)), "<mcp-iam>");
        System.setProperty("cairn.iam.session-store", "memory");
        System.setProperty("server.shutdown", "immediate");
        try {
            server = CairnApplication.start(
                    CairnApplication.Config.ofModel(model, 0, policy())
                            .dataSource(h2)
                            .iamEnabled(true)
                            .introspector(introspector));
        } finally {
            System.clearProperty("cairn.iam.session-store");
            System.clearProperty("server.shutdown");
        }
        http = HttpClient.newHttpClient();
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop();
        }
    }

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
            public Verdict canUseDataset(Principal p, SemanticModel m,
                                         com.liusongbo.cairn.spec.model.Dataset d) {
                return Verdict.ALLOW;
            }

            @Override
            public RowScope rowScope(Principal p, SemanticModel m,
                                     com.liusongbo.cairn.spec.model.Dataset d) {
                return new RowScope.Unrestricted();
            }
        };
    }

    private OAuth2AuthenticatedPrincipal iamPrincipal(String username, List<String> roles) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("username", username);
        attrs.put("displayName", username);
        attrs.put("roles", roles);
        attrs.put("permissions", List.of());
        List<GrantedAuthority> auth = new ArrayList<>();
        for (String r : roles) {
            auth.add(new SimpleGrantedAuthority("ROLE_" + r));
        }
        return new DefaultOAuth2AuthenticatedPrincipal(username, attrs, auth);
    }

    private String base() {
        return "http://127.0.0.1:" + server.port();
    }

    private McpSyncClient streamable(String bearer) {
        var transport = HttpClientStreamableHttpTransport.builder(base())
                .jsonMapper(CairnMcpJson.mapper())
                .endpoint("/mcp")
                .httpRequestCustomizer((b, method, uri, body, ctx) ->
                        b.header("Authorization", "Bearer " + bearer))
                .build();
        McpSyncClient client = McpClient.sync(transport)
                .requestTimeout(Duration.ofSeconds(10))
                .initializationTimeout(Duration.ofSeconds(10))
                .build();
        client.initialize();
        return client;
    }

    private static String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    @DisplayName("未带令牌访问 /mcp、/sse、/mcp/message → 401 JSON，不是匿名放行")
    void unauthenticatedIs401() throws Exception {
        var post = http.send(HttpRequest.newBuilder(URI.create(base() + "/mcp"))
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json, text/event-stream")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(post.statusCode()).isEqualTo(401);
        assertThat(JSON.readTree(post.body()).get("code").asText()).isEqualTo("unauthenticated");

        var sse = http.send(HttpRequest.newBuilder(URI.create(base() + "/sse"))
                        .header("Accept", "text/event-stream").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(sse.statusCode()).isEqualTo(401);

        var msg = http.send(HttpRequest.newBuilder(
                        URI.create(base() + "/mcp/message?sessionId=x"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(msg.statusCode()).isEqualTo(401);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @DisplayName("Bearer 身份进入策略；伪造 X-Cairn-* 头被忽略")
    void bearerIdentityDrivesPolicy() throws Exception {
        introspector.principals.put("tok-user", iamPrincipal("alice", List.of("analyst")));
        introspector.principals.put("tok-admin", iamPrincipal("root", List.of("admin")));

        try (McpSyncClient user = streamable("tok-user");
             McpSyncClient admin = streamable("tok-admin")) {
            var userSecret = user.callTool(new McpSchema.CallToolRequest(
                    "query_metrics", Map.of("metrics", List.of("secret_count"))));
            assertThat(JSON.readTree(text(userSecret)).get("reason").asText())
                    .isEqualTo("FORBIDDEN");
            // 普通指标可查
            var userRevenue = user.callTool(new McpSchema.CallToolRequest(
                    "query_metrics", Map.of("metrics", List.of("revenue"))));
            assertThat(JSON.readTree(text(userRevenue)).get("status").asText())
                    .isEqualTo("compiled");

            var adminSecret = admin.callTool(new McpSchema.CallToolRequest(
                    "query_metrics", Map.of("metrics", List.of("secret_count"))));
            assertThat(JSON.readTree(text(adminSecret)).get("status").asText())
                    .isEqualTo("compiled");
        }
    }

    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    @DisplayName("IAM 模式下伪造 X-Cairn-* 头 + 无令牌 → 401")
    void forgedHeadersIgnored() throws Exception {
        var r = http.send(HttpRequest.newBuilder(URI.create(base() + "/mcp"))
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json, text/event-stream")
                        .header("X-Cairn-User", "hacker")
                        .header("X-Cairn-Roles", "admin")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).isEqualTo(401);
    }
}
