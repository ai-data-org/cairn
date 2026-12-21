package com.liusongbo.cairn.mcp;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.spec.McpSchema;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MCP 协议层的端到端测试 —— **真的起一个服务端子进程**，用官方 SDK 客户端连。
 *
 * <h2>为什么值得起进程</h2>
 *
 * <p>这一层要验的东西在进程内测不到：
 *
 * <ul>
 *   <li>stdio 上 stdout 有没有被日志污染。这是最容易犯、也最难查的错 ——
 *       账号上「本地跑正常、客户端报 parse error」</li>
 *   <li>初始化握手、能力协商、工具列表能不能被客户端看到</li>
 *   <li>工具调用结果的序列化形状</li>
 * </ul>
 *
 * <p>代价是慢（每个用例要起进程），所以只测「协议层特有的约定」，
 * 工具逻辑本身由 {@link CairnToolsTest} 覆盖。这样两边都不浪费。
 */
@DisplayName("MCP 协议：真进程握手与调用")
class CairnMcpProtocolTest {

    /** 最小模型：一个事实表，用来验证工具能被列出与调用。 */
    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: protocol_fixture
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

    @TempDir
    Path tmp;

    private Path modelFile;
    private String dbUrl;

    @BeforeEach
    void writeModel() throws Exception {
        modelFile = tmp.resolve("model.yaml");
        Files.writeString(modelFile, MODEL, StandardCharsets.UTF_8);
        // 合库后 MCP 从 Cairn 库读已发布模型：造一个 H2 库并发布 default 模型。
        // 必须是文件库：子进程是另一个 JVM，内存库不共享。
        dbUrl = "jdbc:h2:file:" + tmp.resolve("cairn").toAbsolutePath()
                + ";MODE=MySQL";
        var ds = new org.h2.jdbcx.JdbcDataSource();
        ds.setURL(dbUrl);
        ds.setUser("sa");
        var session = new org.mybatis.spring.SqlSessionTemplate(
                com.liusongbo.cairn.web.util.CairnDatabase.sessionFactory(ds));
        com.liusongbo.cairn.web.util.SchemaInitializer.ensureSchema(ds);
        var models = session.getMapper(com.liusongbo.cairn.web.mapper.CairnModelMapper.class);
        var versions = session.getMapper(com.liusongbo.cairn.web.mapper.CairnModelVersionMapper.class);
        var releases = session.getMapper(com.liusongbo.cairn.web.mapper.CairnModelReleaseMapper.class);
        com.liusongbo.cairn.web.util.CairnSeed.ensureDefaultModel(models, versions);
        var def = models.selectOne(new com.baomidou.mybatisplus.core.conditions.query
                .LambdaQueryWrapper<com.liusongbo.cairn.web.entity.CairnModel>()
                .eq(com.liusongbo.cairn.web.entity.CairnModel::getName, "default"));
        var now = java.time.Instant.now();
        var draft = new com.liusongbo.cairn.web.entity.CairnModelVersion();
        draft.setModelId(def.getId());
        draft.setVersionNo(versions.selectMaxVersionNo(def.getId()) + 1);
        draft.setStatus(com.liusongbo.cairn.web.entity.CairnModelVersion.Status.DRAFT);
        draft.setDoc(MODEL);
        draft.setRev(1);
        draft.setCreatedBy("test");
        draft.setCreatedAt(now);
        draft.setUpdatedBy("test");
        draft.setUpdatedAt(now);
        versions.insert(draft);
        versions.update(null, new com.baomidou.mybatisplus.core.conditions.update
                .LambdaUpdateWrapper<com.liusongbo.cairn.web.entity.CairnModelVersion>()
                .eq(com.liusongbo.cairn.web.entity.CairnModelVersion::getId, draft.getId())
                .set(com.liusongbo.cairn.web.entity.CairnModelVersion::getStatus,
                        com.liusongbo.cairn.web.entity.CairnModelVersion.Status.PUBLISHED)
                .set(com.liusongbo.cairn.web.entity.CairnModelVersion::getPublishedBy, "test")
                .set(com.liusongbo.cairn.web.entity.CairnModelVersion::getPublishedAt, now)
                .set(com.liusongbo.cairn.web.entity.CairnModelVersion::getUpdatedAt, now));
        var release = new com.liusongbo.cairn.web.entity.CairnModelRelease();
        release.setModelId(def.getId());
        release.setVersionId(draft.getId());
        release.setReleasedBy("test");
        release.setReleasedAt(now);
        release.setNote("test");
        releases.insert(release);
    }

    /**
     * 起一个子进程跑 {@code com.liusongbo.cairn.mcp.Main}，用官方客户端连上。
     *
     * <p>用当前 JVM 的 java 可执行文件与 classpath —— 免去打包。
     */
    private McpSyncClient connect() {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var params = ServerParameters.builder(java)
                .args("-cp", System.getProperty("java.class.path"),
                        "com.liusongbo.cairn.mcp.Main",
                        "--open")
                .addEnvVar("SPRING_DATASOURCE_URL", dbUrl)
                .addEnvVar("SPRING_DATASOURCE_USERNAME", "sa")
                .addEnvVar("SPRING_DATASOURCE_PASSWORD", "")
                .build();
        var transport = new StdioClientTransport(params, CairnMcpJson.mapper());
        McpSyncClient client = McpClient.sync(transport)
                .requestTimeout(Duration.ofSeconds(30))
                .initializationTimeout(Duration.ofSeconds(30))
                .build();
        client.initialize();
        return client;
    }

    private McpSyncClient client;

    @AfterEach
    void close() {
        if (client != null) {
            try {
                client.closeGracefully();
            } catch (Exception ignored) {
                // 关不掉不影响断言结果
            }
        }
    }

    @Test
    @DisplayName("握手后能看到全部 9 个工具")
    void listsTools() {
        client = connect();

        var tools = client.listTools().tools();

        assertThat(tools).extracting(McpSchema.Tool::name)
                .containsExactlyInAnyOrder(
                        "list_metrics", "describe_metric", "get_dimensions",
                        "query_metrics", "join_paths", "lineage", "field_impact",
                        "rejection_stats", "explain_rejection");
    }

    @Test
    @DisplayName("客户端拿到的是结构化结果，不是一堆日志 —— stdout 没有被污染")
    void stdoutIsClean() {
        client = connect();

        var result = client.callTool(new McpSchema.CallToolRequest(
                "list_metrics", Map.of()));

        assertThat(result.isError()).isFalse();
        assertThat(result.content()).isNotEmpty();
        // 文本内容必须是一段合法 JSON 对象。若 stdout 混进了日志，
        // 这里会拿到解析失败或夹杂非 JSON 行 —— 那正是要防的。
        String text = ((McpSchema.TextContent) result.content().get(0)).text();
        assertThat(text.trim()).startsWith("{").endsWith("}");
    }

    @Test
    @DisplayName("list_metrics 返回指标与所属表")
    void listMetrics() {
        client = connect();

        var result = client.callTool(new McpSchema.CallToolRequest(
                "list_metrics", Map.of()));

        assertThat(text(result)).contains("revenue").contains("orders");
    }

    @Test
    @DisplayName("query_metrics 未配数据源时返回 compiled + 说明")
    void queryWithoutDatasource() {
        client = connect();

        var result = client.callTool(new McpSchema.CallToolRequest(
                "query_metrics", Map.of(
                        "metrics", List.of("revenue"),
                        "groupBy", List.of("orders.region"))));

        String text = text(result);
        assertThat(text).contains("\"status\":\"compiled\"");
        assertThat(text).contains("未配置数据源");
    }

    @Test
    @DisplayName("get_dimensions 不返回会 fan-out 的维度")
    void getDimensionsFiltersUnsafe() {
        client = connect();

        var result = client.callTool(new McpSchema.CallToolRequest(
                "get_dimensions", Map.of("metric", "revenue")));

        String text = text(result);
        assertThat(text).contains("orders.region");
        // 这个模型里 orders 是唯一的事实表，所有字段都在它自己身上，
        // 所以这里只需要确认「返回了非空的安全维度」即可 ——
        // fan-out 的具体判定由 CairnToolsTest 覆盖。
        assertThat(text).contains("\"dimensions\":[");
    }

    @Test
    @DisplayName("缺参数时是工具级错误，而不是让连接断掉")
    void missingArgumentKeepsConnectionAlive() {
        client = connect();

        var bad = client.callTool(new McpSchema.CallToolRequest(
                "get_dimensions", Map.of()));
        assertThat(bad.isError()).isTrue();

        // 连接还活着：紧接着的调用仍正常
        var good = client.callTool(new McpSchema.CallToolRequest(
                "list_metrics", Map.of()));
        assertThat(good.isError()).isFalse();
    }

    @Test
    @DisplayName("服务端进程的 stdout 只有 JSON-RPC —— logback 状态日志也不例外")
    void serverStdoutHasOnlyProtocol() throws Exception {
        // 这条单独起一个裸进程、直接读它的第一行 stdout。
        // 为什么不用 MCP 客户端：客户端会把非法行吞掉或重试，
        // 而这里要的是「原始字节里有没有脏东西」。
        //
        // 实测踩过：logback 初始化时会往 System.out 打
        // `|-INFO in ch.qos.logback...`，那发生在任何 app 代码之前，
        // appender 指向 stderr 也拦不住 —— 只能在配置里关掉状态输出。
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var pb = new ProcessBuilder(
                java, "-cp", System.getProperty("java.class.path"),
                "com.liusongbo.cairn.mcp.Main",
                "--open")
                .redirectErrorStream(false);
        pb.environment().put("SPRING_DATASOURCE_URL", dbUrl);
        pb.environment().put("SPRING_DATASOURCE_USERNAME", "sa");
        pb.environment().put("SPRING_DATASOURCE_PASSWORD", "");
        var proc = pb.start();
        try {
            try (var out = proc.getOutputStream()) {
                out.write(("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                        + "\"params\":{\"protocolVersion\":\"2024-11-05\","
                        + "\"capabilities\":{},\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}}\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            // 关闭 stdin 会触发 EOF；先读第一行再让它结束
            var reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
            String firstLine = reader.readLine();

            assertThat(firstLine)
                    .as("stdout 的第一行必须是 JSON-RPC，否则客户端解析失败")
                    .isNotNull()
                    .startsWith("{\"jsonrpc\"");
        } finally {
            proc.destroy();
            proc.waitFor();
        }
    }

    private static String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }
}
