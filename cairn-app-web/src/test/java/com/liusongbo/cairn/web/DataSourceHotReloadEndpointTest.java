package com.liusongbo.cairn.web;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 数据源热更新端到端：服务启动时没有任何数据源，在配置台登记后 /query 立即可执行；
 * 修改指向另一个库后立即查到新库的数据；删除后又回到 503 no_datasource。
 */
@DisplayName("数据源热更新（HTTP 端到端）")
class DataSourceHotReloadEndpointTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MASTER_KEY_PROP = "cairn.secret.master-key";

    private CairnApplication.Running app;
    private HttpClient http;
    private String base;
    private String urlA;
    private String urlB;

    @BeforeEach
    void start() throws Exception {
        System.setProperty(MASTER_KEY_PROP,
                java.util.Base64.getEncoder().encodeToString(new byte[32]));
        urlA = bizDb("hot_ep_a", 1);
        urlB = bizDb("hot_ep_b", 2);

        var cairnDb = new org.h2.jdbcx.JdbcDataSource();
        cairnDb.setURL("jdbc:h2:mem:hotep" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;MODE=MySQL");
        cairnDb.setUser("sa");

        // 启动时没有业务数据源（既没有注册表条目，也没有 CAIRN_JDBC_URL）
        var cfg = CairnApplication.Config.ofDataSource(cairnDb, 0)
                .adminDialect("mysql");
        cfg.modelProvider = new com.liusongbo.cairn.web.service.StoreBackedProvider(
                com.liusongbo.cairn.web.config.TestDb.mapper(cairnDb, com.liusongbo.cairn.web.mapper.CairnModelMapper.class),
                com.liusongbo.cairn.web.config.TestDb.mapper(cairnDb, com.liusongbo.cairn.web.mapper.CairnModelVersionMapper.class));
        cfg.policy = com.liusongbo.cairn.spec.auth.Policies.open();
        app = CairnApplication.start(cfg);
        base = "http://127.0.0.1:" + app.port();
        http = HttpClient.newHttpClient();
    }

    @AfterEach
    void stop() {
        try {
            if (app != null) {
                app.stop();
            }
        } finally {
            System.clearProperty(MASTER_KEY_PROP);
        }
    }

    private static String bizDb(String name, int rows) throws Exception {
        String url = "jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1;MODE=MySQL";
        try (Connection c = DriverManager.getConnection(url, "sa", "");
             Statement st = c.createStatement()) {
            st.execute("CREATE SCHEMA IF NOT EXISTS dw");
            st.execute("CREATE TABLE dw.orders (id INT PRIMARY KEY, amount INT)");
            for (int i = 1; i <= rows; i++) {
                st.execute("INSERT INTO dw.orders VALUES (" + i + ", " + (i * 10) + ")");
            }
            st.execute("CREATE USER IF NOT EXISTS cairn PASSWORD 'pw'");
            st.execute("ALTER USER cairn ADMIN TRUE");
        }
        return url;
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "application/json");
        if (method.equals("GET") || method.equals("DELETE")) {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            b.method(method, HttpRequest.BodyPublishers.ofString(
                    body == null ? "{}" : body, StandardCharsets.UTF_8));
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private JsonNode query() throws Exception {
        HttpResponse<String> r = send("POST", "/query",
                "{\"model\":\"hot\",\"metrics\":[\"revenue\"],\"dialect\":\"mysql\"}");
        return JSON.readTree(r.body());
    }

    private void publishModel() throws Exception {
        send("POST", "/api/v1/models", "{\"name\":\"hot\",\"description\":\"t\"}");
        var created = send("POST", "/api/v1/models/hot/versions",
                JSON.createObjectNode().put("doc", """
                        version: "0.3.0.dev0"
                        name: hot
                        datasets:
                          - name: orders
                            source: dw.orders
                            primary_key: [id]
                            fields:
                              - name: id
                                expression: {sql: id}
                              - name: amount
                                expression: {sql: amount}
                                datatype: Decimal
                            metrics:
                              - name: revenue
                                expression: {sql: SUM(amount)}
                                datatype: Decimal
                        """).toString());
        long id = JSON.readTree(created.body()).get("data").get("id").asLong();
        var pub = send("POST", "/api/v1/versions/" + id + "/publish", "{\"by\":\"t\"}");
        assertThat(pub.statusCode()).as(pub.body()).isEqualTo(200);
    }

    @Test
    @DisplayName("启动为空 → 登记后立即能查 → 改 URL 立即换库 → 删除后回到 503")
    void registerQueryUpdateDelete() throws Exception {
        publishModel();

        // 启动时没有数据源
        var before = query();
        assertThat(before.get("code").asText()).isEqualTo("no_datasource");

        // 登记 dw → 指向 A 库（1 行）
        var created = send("POST", "/api/v1/datasources",
                "{\"name\":\"dw\",\"jdbcUrl\":\"" + urlA + "\",\"username\":\"cairn\","
                        + "\"dialect\":\"mysql\",\"password\":\"pw\"}");
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);

        var first = query();
        assertThat(first.toString()).contains("\"status\":\"executed\"");
        assertThat(first.get("rows").get(0).get(0).asInt()).isEqualTo(10);

        // 改 URL 指向 B 库（2 行）
        int rev = JSON.readTree(send("GET", "/api/v1/datasources", null).body())
                .get("data").get("datasources").get(0).get("rev").asInt();
        var updated = send("PUT", "/api/v1/datasources/dw",
                "{\"jdbcUrl\":\"" + urlB + "\",\"rev\":" + rev + "}");
        assertThat(updated.statusCode()).as(updated.body()).isEqualTo(200);

        var second = query();
        assertThat(second.toString()).contains("\"status\":\"executed\"");
        assertThat(second.get("rows").get(0).get(0).asInt()).isEqualTo(30);

        // 删除 → 回到没有数据源
        assertThat(send("DELETE", "/api/v1/datasources/dw", null).statusCode()).isEqualTo(200);
        var after = query();
        assertThat(after.get("code").asText()).isEqualTo("no_datasource");
    }
}
