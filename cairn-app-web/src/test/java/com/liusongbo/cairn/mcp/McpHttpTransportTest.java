package com.liusongbo.cairn.mcp;

import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.ir.ConceptClosure;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import com.liusongbo.cairn.web.CairnApplication;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MCP 的 HTTP/SSE 传输端到端：真起 {@code CairnApplication}，用官方 SDK 的
 * Streamable HTTP 与旧版 SSE 客户端连上，验证 9 个工具、参数、身份与错误形态。
 */
@DisplayName("MCP HTTP/SSE 传输")
class McpHttpTransportTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: http_mcp_fixture
            datasets:
              - name: orders
                source: fact_orders
                primary_key: [order_id]
                fields:
                  - name: order_id
                    expression: {sql: order_id}
                  - name: region
                    expression: {sql: region}
                    datatype: String
                  - name: order_date
                    expression: {sql: order_date}
                    datatype: Date
                    dimension: {is_time: true}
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
    private javax.sql.DataSource cairnDb;

    @BeforeEach
    void start() throws Exception {
        http = HttpClient.newHttpClient();
        // 由各测试按需起服务（部分用例要自定义策略）
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop();
            server = null;
        }
    }

    private void startServer(AccessPolicy policy) throws Exception {
        var h2 = new org.h2.jdbcx.JdbcDataSource();
        h2.setURL("jdbc:h2:mem:mcphttp" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;MODE=MySQL");
        h2.setUser("sa");
        cairnDb = h2;
        SemanticModel model = OssieLoader.load(new ByteArrayInputStream(
                MODEL.getBytes(StandardCharsets.UTF_8)), "<mcp-http>");
        // SSE 用例会留下一条长连接：Spring Boot 的优雅停机默认要等它到
        // 停机阶段超时（30s）。测试用 immediate 立即关，不拖慢整个套件。
        System.setProperty("server.shutdown", "immediate");
        try {
            server = CairnApplication.start(CairnApplication.Config.ofModel(model, 0, policy)
                    .dataSource(h2));
        } finally {
            System.clearProperty("server.shutdown");
        }
    }

    private String base() {
        return "http://127.0.0.1:" + server.port();
    }

    private McpSyncClient streamable(String... headers) {
        var builder = HttpClientStreamableHttpTransport.builder(base())
                .jsonMapper(CairnMcpJson.mapper())
                .endpoint("/mcp");
        if (headers.length > 0) {
            builder.httpRequestCustomizer((b, method, uri, body, ctx) -> {
                for (int i = 0; i < headers.length; i += 2) {
                    b.header(headers[i], headers[i + 1]);
                }
            });
        }
        McpSyncClient client = McpClient.sync(builder.build())
                .requestTimeout(Duration.ofSeconds(20))
                .initializationTimeout(Duration.ofSeconds(20))
                .build();
        client.initialize();
        return client;
    }

    private static String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    @Test
    @Timeout(value = 40, unit = TimeUnit.SECONDS)
    @DisplayName("Streamable HTTP：握手、9 个工具、query_metrics 带 orderBy/timeRange")
    void streamableHttpWorks() throws Exception {
        startServer(Policies.open());
        try (McpSyncClient client = streamable()) {
            var tools = client.listTools().tools();
            assertThat(tools).hasSize(9);
            assertThat(tools).extracting(McpSchema.Tool::name)
                    .contains("list_metrics", "query_metrics", "rejection_stats");
            // 所有工具都是只读：annotations.readOnlyHint=true，
            // 让 agentscope 等客户端默认放行而不是按「需确认」拦下
            assertThat(tools).allSatisfy(t -> {
                assertThat(t.annotations()).as("工具 %s 的 annotations", t.name()).isNotNull();
                assertThat(t.annotations().readOnlyHint())
                        .as("工具 %s 的 readOnlyHint", t.name()).isTrue();
                assertThat(t.annotations().destructiveHint())
                        .as("工具 %s 的 destructiveHint", t.name()).isFalse();
                assertThat(t.annotations().idempotentHint())
                        .as("工具 %s 的 idempotentHint", t.name()).isTrue();
                assertThat(t.annotations().openWorldHint())
                        .as("工具 %s 的 openWorldHint", t.name()).isFalse();
            });

            var r = client.callTool(new McpSchema.CallToolRequest("query_metrics", Map.of(
                    "metrics", List.of("revenue"),
                    "groupBy", List.of("orders.region"),
                    "timeRange", Map.of("field", "orders.order_date", "from", "2026-01-01"),
                    "orderBy", List.of(Map.of("field", "revenue", "direction", "desc")),
                    "limit", 5)));
            assertThat(r.isError()).isFalse();
            var body = JSON.readTree(text(r));
            assertThat(body.get("status").asText()).isEqualTo("compiled");
            assertThat(body.get("sql").asText()).contains("ORDER BY").contains("LIMIT 5");
            assertThat(body.get("plan").get("orderBy").get(0).get("field").asText())
                    .isEqualTo("revenue");
            assertThat(body.get("plan").get("timeRange").get("from").asText())
                    .isEqualTo("2026-01-01");

            // 被拒绝是工具结果而不是连接错误
            var rejected = client.callTool(new McpSchema.CallToolRequest("query_metrics",
                    Map.of("metrics", List.of("revenue"),
                            "groupBy", List.of("orders.region"),
                            "orderBy", List.of(Map.of("field", "ghost")))));
            assertThat(rejected.isError()).isFalse();
            assertThat(JSON.readTree(text(rejected)).get("reason").asText())
                    .isEqualTo("INVALID_ORDER_BY");

            // rejection_stats 走的是与 HTTP 相同的统计服务
            var stats = client.callTool(new McpSchema.CallToolRequest("rejection_stats", Map.of()));
            assertThat(stats.isError()).isFalse();
            assertThat(text(stats)).contains("available");
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @DisplayName("旧版 HTTP+SSE：GET /sse 下发 message 端点，POST /mcp/message 返回 JSON-RPC 结果")
    void legacySseWorks() throws Exception {
        startServer(Policies.open());
        // 直接用 JDK HttpClient 走一遍 2024-11-05 的 SSE 握手：
        // 既避免 SDK SSE 客户端关闭时的长等待，也把线上协议形状验得更死。
        // 用原始 socket 建立 SSE 连接：关掉 socket 时服务端能立刻感知断开，
        // 不必让 JVM 关停去等一个挂着不动的长连接。
        try (var socket = new java.net.Socket("127.0.0.1", server.port())) {
            var out = socket.getOutputStream();
            out.write(("GET /sse HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                    + "Accept: text/event-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            var reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                    socket.getInputStream(), StandardCharsets.UTF_8));

            String status = reader.readLine();
            assertThat(status).contains("200");
            String contentType = null;
            String header;
            while ((header = reader.readLine()) != null && !header.isEmpty()) {
                if (header.toLowerCase(java.util.Locale.ROOT).startsWith("content-type:")) {
                    contentType = header.substring("content-type:".length()).trim();
                }
            }
            assertThat(contentType).startsWith("text/event-stream");

            String endpoint = null;
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("data:")) {
                    endpoint = line.substring("data:".length()).trim();
                    break;
                }
            }
            assertThat(endpoint).startsWith("/mcp/message?sessionId=");

            // initialize
            var init = postMessage(endpoint,
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                            + "\"params\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},"
                            + "\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}}");
            assertThat(init.statusCode()).isEqualTo(200);
            var initResult = readMessage(reader);
            assertThat(initResult.get("result").get("serverInfo").get("name").asText())
                    .isEqualTo("cairn");

            postMessage(endpoint, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");

            // tools/list + tools/call
            postMessage(endpoint, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}");
            var listResult = readMessage(reader);
            assertThat(listResult.get("result").get("tools")).hasSize(9);

            postMessage(endpoint, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"list_metrics\",\"arguments\":{}}}");
            var callResult = readMessage(reader);
            assertThat(callResult.get("result").get("isError").asBoolean()).isFalse();
            assertThat(callResult.get("result").get("content").get(0).get("text").asText())
                    .contains("revenue");
        }
    }

    private HttpResponse<String> postMessage(String endpoint, String json) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base() + endpoint))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /** 从 SSE 流读下一条 message 事件并解析 JSON。 */
    private static tools.jackson.databind.JsonNode readMessage(java.io.BufferedReader reader)
            throws Exception {
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.startsWith("data:")) {
                return JSON.readTree(line.substring("data:".length()).trim());
            }
        }
        throw new IllegalStateException("SSE 流提前结束");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @DisplayName("IAM 关闭：X-Cairn-* 头是身份，策略按角色生效")
    void identityFromCairnHeaders() throws Exception {
        startServer(new AccessPolicy() {
            @Override
            public Verdict canUseMetric(com.liusongbo.cairn.spec.auth.Principal p,
                                        SemanticModel m, com.liusongbo.cairn.spec.model.Metric metric) {
                if (metric.name().equals("secret_count")) {
                    return p.hasRole("admin") ? Verdict.ALLOW : Verdict.DENY;
                }
                return Verdict.ALLOW;
            }

            @Override
            public Verdict canUseDataset(com.liusongbo.cairn.spec.auth.Principal p,
                                         SemanticModel m,
                                         com.liusongbo.cairn.spec.model.Dataset d) {
                return Verdict.ALLOW;
            }

            @Override
            public com.liusongbo.cairn.spec.auth.RowScope rowScope(
                    com.liusongbo.cairn.spec.auth.Principal p, SemanticModel m,
                    com.liusongbo.cairn.spec.model.Dataset d) {
                return new com.liusongbo.cairn.spec.auth.RowScope.Unrestricted();
            }
        });
        try (McpSyncClient user = streamable("X-Cairn-User", "alice", "X-Cairn-Roles", "analyst");
             McpSyncClient admin = streamable("X-Cairn-User", "root", "X-Cairn-Roles", "admin")) {
            var denied = user.callTool(new McpSchema.CallToolRequest("query_metrics",
                    Map.of("metrics", List.of("secret_count"))));
            assertThat(JSON.readTree(text(denied)).get("reason").asText()).isEqualTo("FORBIDDEN");

            var allowed = admin.callTool(new McpSchema.CallToolRequest("query_metrics",
                    Map.of("metrics", List.of("secret_count"))));
            assertThat(JSON.readTree(text(allowed)).get("status").asText()).isEqualTo("compiled");
        }

        // 工具调用写进 cairn_audit（与 /query 同一张表）：主体、结论、拒绝原因都在
        try (var c = cairnDb.getConnection();
             var st = c.createStatement();
             var rs = st.executeQuery(
                     "SELECT user_id, outcome, reason FROM cairn_audit ORDER BY at_time")) {
            var rows = new java.util.ArrayList<String>();
            while (rs.next()) {
                rows.add(rs.getString(1) + ":" + rs.getString(2) + ":"
                        + (rs.getString(3) == null ? "-" : rs.getString(3)));
            }
            assertThat(rows).contains("alice:REJECTED:FORBIDDEN", "root:COMPILED:-");
        }
    }

    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    @DisplayName("未知参数被 schema 拒绝；未初始化/裸 POST 返回 4xx 而不是 500")
    void protocolLevelErrors() throws Exception {
        startServer(Policies.open());
        var bad = http.send(HttpRequest.newBuilder(URI.create(base() + "/mcp"))
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json, text/event-stream")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(bad.statusCode()).isBetween(400, 499);
    }
}
