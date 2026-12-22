package com.liusongbo.cairn.mcp;

import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.ir.ConceptClosure;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link CairnMcpServer} 的 **JVM 内** 测试：用管道把 JSON-RPC 喂进去。
 *
 * <h2>和 {@link CairnMcpProtocolTest} 的分工</h2>
 *
 * <p>协议测试起真子进程，验的是「stdio 上线格式对不对」「stdout 干不干净」；
 * 那类测试 jacoco 统计不到（覆盖率在另一个 JVM）。
 *
 * <p>这一组在同一个 JVM 里跑，验的是**工具注册与结果渲染**：
 * 五个工具都在、schema 形状对、handler 真的被调用、结构化字段与文本一致。
 * 覆盖率也因此能反映出来。
 *
 * <p>用管道而不是 mock：stdio 的读写是这一层最容易出错的地方
 * （编码、换行、flush），直接走真实的流比 mock 诚实。
 */
@DisplayName("MCP 服务端（JVM 内）")
class CairnMcpServerTest {

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: inproc_fixture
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
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
                metrics:
                  - name: revenue
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
            """;

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 一个连上来的客户端：往服务端写、从服务端读。 */
    private record Harness(Writer toServer, BufferedReader fromServer) {
    }

    /**
     * 起服务端并接好管道。服务端读 {@code inPipe}，写 {@code outPipe}。
     */
    private Harness startServer(CairnTools tools) throws Exception {
        var pipes = new PipedStreams();
        new CairnMcpServer(tools).start(pipes.serverIn, pipes.serverOut,
                CairnMcpJson.mapper());
        return new Harness(
                new OutputStreamWriter(pipes.clientOut, StandardCharsets.UTF_8),
                new BufferedReader(new InputStreamReader(pipes.clientIn, StandardCharsets.UTF_8)));
    }

    /** 两对管道：客户端 → 服务端，服务端 → 客户端。 */
    private static final class PipedStreams {
        final PipedOutputStream clientOut = new PipedOutputStream();
        final PipedInputStream serverIn = new PipedInputStream(clientOut, 64 * 1024);
        final PipedOutputStream serverOut = new PipedOutputStream();
        final PipedInputStream clientIn = new PipedInputStream(serverOut, 64 * 1024);

        PipedStreams() throws Exception {
            // 管道缓冲够大，避免写端阻塞在服务端读之前
        }
    }

    private static void send(Writer w, String json) throws Exception {
        w.write(json);
        w.write("\n");
        w.flush();
    }

    /** 读一行并解析。返回 null 表示超时/流结束。 */
    private static JsonNode readJson(BufferedReader r) throws Exception {
        String line = r.readLine();
        return line == null ? null : JSON.readTree(line);
    }

    private static CairnTools tools() throws Exception {
        var model = OssieLoader.load(
                new ByteArrayInputStream(MODEL.getBytes(StandardCharsets.UTF_8)),
                "<inproc>");
        return new CairnTools(model, Policies.open(), SqlDialect.MYSQL,
                ConceptClosure.none(), null);
    }

    /**
     * 完成握手，返回已初始化的会话。
     *
     * <p>initialize 是必须的 —— 客户端在握手之前发 tools/list 会被拒。
     */
    private Harness handshake(CairnTools tools) throws Exception {
        var h = startServer(tools);
        send(h.toServer(), "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                + "\"params\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},"
                + "\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}}");
        var init = readJson(h.fromServer());
        assertThat(init).isNotNull();
        assertThat(init.get("result").get("serverInfo").get("name").asText())
                .isEqualTo("cairn");

        send(h.toServer(), "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
        return h;
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    @DisplayName("握手返回 serverInfo 与工具能力")
    void initialize() throws Exception {
        var h = startServer(tools());
        send(h.toServer(), "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                + "\"params\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},"
                + "\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}}");

        var r = readJson(h.fromServer());

        assertThat(r.get("result").get("serverInfo").get("version").asText())
                .isEqualTo("0.1.0");
        assertThat(r.get("result").get("capabilities").has("tools")).isTrue();
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    @DisplayName("tools/list 返回全部工具，schema 都是 object 且 required 正确")
    void listsTools() throws Exception {
        var h = handshake(tools());
        send(h.toServer(), "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}");

        var r = readJson(h.fromServer());
        var tools = r.get("result").get("tools");

        assertThat(tools).hasSize(9);
        var byName = new java.util.HashMap<String, JsonNode>();
        for (var t : tools) {
            byName.put(t.get("name").asText(), t);
        }
        assertThat(byName).containsKeys("list_metrics", "describe_metric",
                "get_dimensions", "query_metrics", "join_paths",
                "lineage", "field_impact", "explain_rejection");

        // 每个工具都带只读注解（stdio 与 HTTP 共用 toolSpecs）
        for (var t : tools) {
            var ann = t.get("annotations");
            assertThat(ann).as("工具 %s 的 annotations", t.get("name").asText()).isNotNull();
            assertThat(ann.get("readOnlyHint").asBoolean()).isTrue();
            assertThat(ann.get("destructiveHint").asBoolean()).isFalse();
        }

        // query_metrics 必须要求 metrics
        var qm = byName.get("query_metrics").get("inputSchema");
        assertThat(qm.get("type").asText()).isEqualTo("object");
        assertThat(qm.get("required").toString()).contains("metrics");
        assertThat(qm.get("additionalProperties").asBoolean())
                .as("未知参数必须拒绝，不能静默忽略").isFalse();
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    @DisplayName("tools/call list_metrics：文本与结构化内容一致")
    void callListMetrics() throws Exception {
        var h = handshake(tools());
        send(h.toServer(), "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"list_metrics\",\"arguments\":{}}}");

        var r = readJson(h.fromServer()).get("result");

        assertThat(r.get("isError").asBoolean()).isFalse();
        var text = JSON.readTree(r.get("content").get(0).get("text").asText());
        assertThat(text.get("metrics").get(0).get("name").asText()).isEqualTo("revenue");
        // 结构化内容必须等于文本内容 —— 两个客户端看到不同答案是灾难
        assertThat(r.get("structuredContent").get("metrics"))
                .isEqualTo(text.get("metrics"));
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    @DisplayName("tools/call get_dimensions：只返回安全维度")
    void callGetDimensions() throws Exception {
        var h = handshake(tools());
        send(h.toServer(), "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"get_dimensions\",\"arguments\":{\"metric\":\"revenue\"}}}");

        var r = readJson(h.fromServer()).get("result");
        var d = JSON.readTree(r.get("content").get(0).get("text").asText());

        assertThat(d.get("metric").asText()).isEqualTo("revenue");
        assertThat(d.get("dimensions").toString()).contains("orders.region");
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    @DisplayName("tools/call query_metrics：未配数据源时只编译并说明")
    void callQueryMetrics() throws Exception {
        var h = handshake(tools());
        send(h.toServer(), "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"query_metrics\",\"arguments\":"
                + "{\"metrics\":[\"revenue\"],\"groupBy\":[\"orders.region\"]}}}");

        var r = readJson(h.fromServer()).get("result");
        var d = JSON.readTree(r.get("content").get(0).get("text").asText());

        assertThat(d.get("status").asText()).isEqualTo("compiled");
        assertThat(d.get("executed").asBoolean()).isFalse();
        assertThat(d.get("note").asText()).contains("未配置数据源");
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    @DisplayName("tools/call explain_rejection：给出原因与建议")
    void callExplain() throws Exception {
        var h = handshake(tools());
        send(h.toServer(), "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"explain_rejection\",\"arguments\":"
                + "{\"metrics\":[\"ghost\"]}}}");

        var r = readJson(h.fromServer()).get("result");
        var d = JSON.readTree(r.get("content").get(0).get("text").asText());

        assertThat(d.get("status").asText()).isEqualTo("rejected");
        assertThat(d.get("reason").asText()).isNotBlank();
        assertThat(d.get("suggestion").asText()).isNotBlank();
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    @DisplayName("tools/call rejection_stats：没有审计来源时返回 available=false 的说明")
    void callRejectionStats() throws Exception {
        var h = handshake(tools());
        send(h.toServer(), "{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"rejection_stats\",\"arguments\":{\"days\":7}}}");

        var r = readJson(h.fromServer()).get("result");
        assertThat(r.get("isError").asBoolean()).isFalse();
        var d = JSON.readTree(r.get("content").get(0).get("text").asText());
        assertThat(d.get("available").asBoolean()).isFalse();
        assertThat(d.get("reason").asText()).contains("审计");
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    @DisplayName("缺参数是工具级错误，连接不断")
    void missingArgumentIsToolError() throws Exception {
        var h = handshake(tools());
        send(h.toServer(), "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"get_dimensions\",\"arguments\":{}}}");

        var r = readJson(h.fromServer()).get("result");
        assertThat(r.get("isError").asBoolean()).isTrue();

        // 连接还活着
        send(h.toServer(), "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"list_metrics\",\"arguments\":{}}}");
        var next = readJson(h.fromServer()).get("result");
        assertThat(next.get("isError").asBoolean()).isFalse();
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    @DisplayName("describe_metric 的不存在指标报错，不返回空壳")
    void describeUnknownMetric() throws Exception {
        var h = handshake(tools());
        send(h.toServer(), "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"describe_metric\",\"arguments\":{\"metric\":\"nope\"}}}");

        var r = readJson(h.fromServer()).get("result");
        assertThat(r.get("isError").asBoolean()).isTrue();
        assertThat(r.get("content").get(0).get("text").asText()).contains("nope");
    }
}
