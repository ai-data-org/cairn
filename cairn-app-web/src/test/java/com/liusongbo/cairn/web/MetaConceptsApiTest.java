package com.liusongbo.cairn.web;

import com.liusongbo.cairn.web.config.ModelStore;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 阶段 1 组 A：{@code /api/v1/meta}、{@code /api/v1/concepts} 的端到端测试。
 *
 * <p>契约测试只验路由表面的（状态码, code）；这里验「新路径返回统一封套，
 * 且 data 内容与老路径一致」。业务内容本身由 {@code AdminApiTest}
 * 覆盖，这里只抽一条有概念、有引用的路径证明搬运没有丢数据。
 */
@DisplayName("阶段 1 组 A：/api/v1/meta 与 /api/v1/concepts")
class MetaConceptsApiTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private Connection conn;
    private CairnApplication.Running admin;
    private final HttpClient http = HttpClient.newHttpClient();
    private String base;

    @BeforeEach
    void start() throws Exception {
        conn = DriverManager.getConnection(
                "jdbc:h2:mem:groupA" + System.nanoTime()
                        + ";DB_CLOSE_DELAY=-1;MODE=MySQL", "sa", "");
        var store = new ModelStore(conn);
        store.ensureSchema();
        admin = CairnApplication.start(CairnApplication.Config.ofStore(store, 0)
                .adminDialect("mysql"));
        base = "http://127.0.0.1:" + admin.port();
    }

    @AfterEach
    void stop() throws Exception {
        admin.stop();
        conn.close();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "application/json");
        var req = body == null ? b.POST(HttpRequest.BodyPublishers.noBody())
                : b.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return http.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> put(String path, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path))
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private JsonNode json(HttpResponse<String> r) throws Exception {
        return JSON.readTree(r.body());
    }

    /** 成功响应里的 data 部分。 */
    private JsonNode data(HttpResponse<String> r) throws Exception {
        return json(r).get("data");
    }

    /** 通过 /api/v1 前缀（老分派兜底）发布一个含 Dept / TechDept 的本体。 */
    private void publishOntology() throws Exception {
        assertThat(post("/api/v1/ontologies", "{\"name\":\"org\",\"description\":\"t\"}")
                .statusCode()).isEqualTo(201);
        String seed = "ontology:\n  - {concept: Root, type: EntityType}\n";
        var draft = post("/api/v1/ontologies/org/versions",
                JSON.createObjectNode().put("doc", seed).toString());
        long id = data(draft).get("id").asLong();
        int rev = data(draft).get("rev").asInt();
        String doc = """
                ontology:
                  - {concept: Dept, type: EntityType}
                  - {concept: TechDept, type: EntityType, extends: [Dept]}
                """;
        assertThat(put("/api/v1/ontology-versions/" + id,
                JSON.createObjectNode().put("doc", doc).put("rev", rev).toString())
                .statusCode()).isEqualTo(200);
        assertThat(post("/api/v1/ontology-versions/" + id + "/publish", null).statusCode())
                .isEqualTo(200);
    }

    /** 通过 /api/v1 前缀发布一个把 orders.dept 挂到 Dept 概念上的模型。 */
    private void publishModelWithDept() throws Exception {
        assertThat(post("/api/v1/models", "{\"name\":\"retail\",\"description\":\"t\"}")
                .statusCode()).isEqualTo(201);
        String seed = """
                version: "0.3.0.dev0"
                name: retail
                datasets:
                  - name: seed
                    source: dw.seed
                    primary_key: [id]
                    fields:
                      - name: id
                        expression: {sql: id}
                """;
        var created = post("/api/v1/models/retail/versions",
                JSON.createObjectNode().put("doc", seed).toString());
        long id = data(created).get("id").asLong();
        int rev = data(created).get("rev").asInt();
        String doc = """
                version: "0.3.0.dev0"
                name: retail
                datasets:
                  - name: orders
                    source: dw.orders
                    primary_key: [id]
                    fields:
                      - name: id
                        expression: {sql: id}
                      - name: dept
                        expression: {sql: dept}
                        nonportable_extensions:
                          - vendor_name: cairn
                            data: {concept: Dept}
                """;
        assertThat(put("/api/v1/versions/" + id,
                JSON.createObjectNode().put("doc", doc).put("rev", rev).toString())
                .statusCode()).isEqualTo(200);
        assertThat(post("/api/v1/versions/" + id + "/publish", null).statusCode())
                .isEqualTo(200);
    }

    @Test
    @DisplayName("GET /api/v1/meta：统一封套里带 data.dialect")
    void metaReturnsEnvelope() throws Exception {
        var r = get("/api/v1/meta");

        assertThat(r.statusCode()).isEqualTo(200);
        var body = json(r);
        assertThat(body.get("code").asInt()).isEqualTo(200);
        assertThat(body.get("message").asText()).isEqualTo("success");
        assertThat(body.get("data").get("dialect").asText()).isEqualTo("mysql");
        assertThat(body.has("status")).isFalse();
    }

    @Test
    @DisplayName("GET /api/v1/concepts：封套里的概念树、引用计数与老路径一致")
    void conceptsMatchLegacyData() throws Exception {
        publishOntology();
        publishModelWithDept();

        var modern = json(get("/api/v1/concepts"));

        assertThat(modern.get("code").asInt()).isEqualTo(200);
        assertThat(modern.get("message").asText()).isEqualTo("success");
        var data = modern.get("data");
        assertThat(data.has("ontologyName")).isTrue();
        assertThat(data.get("empty").asBoolean()).isFalse();
        assertThat(data.get("danglingRefCount").asInt()).isZero();

        JsonNode dept = null;
        for (var c : data.get("concepts")) {
            if ("Dept".equals(c.get("concept").asText())) {
                dept = c;
            }
        }
        assertThat(dept).isNotNull();
        assertThat(dept.get("refCount").asInt()).isEqualTo(1);
        assertThat(dept.get("refs").toString()).contains("orders.dept");
        assertThat(dept.get("children").toString()).contains("TechDept");
    }
}
