package com.liusongbo.cairn.web;

import com.liusongbo.cairn.web.config.TestDb;
import com.liusongbo.cairn.web.mapper.CairnModelMapper;
import com.liusongbo.cairn.web.mapper.CairnModelVersionMapper;
import com.liusongbo.cairn.web.service.StoreBackedProvider;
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
 * 多实例部署的一致性：两个 Cairn 实例共享同一个 Cairn 库与业务库
 * （不重启任何实例），在一个实例上做的配置变更要收敛到另一个实例。
 *
 * <p>覆盖：数据源注册/删除（连接池跨实例热更新）、模型发布、权限策略保存
 * （查询侧 422 FORBIDDEN 立即解除/恢复）、本体发布（概念列表跨实例可见）。
 */
@DisplayName("多实例部署的一致性")
class ClusterConsistencyTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MASTER_KEY_PROP = "cairn.secret.master-key";

    private DataSource cairnDb;
    private CairnApplication.Running a;
    private CairnApplication.Running b;
    private HttpClient http;
    private String baseA;
    private String baseB;
    private String bizUrl;

    @BeforeEach
    void start() throws Exception {
        System.setProperty(MASTER_KEY_PROP,
                java.util.Base64.getEncoder().encodeToString(new byte[32]));

        var h2 = new org.h2.jdbcx.JdbcDataSource();
        h2.setURL("jdbc:h2:mem:cluster" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;MODE=MySQL");
        h2.setUser("sa");
        cairnDb = h2;
        TestDb.initSchema(cairnDb);

        bizUrl = bizDb("cluster_biz" + System.nanoTime());

        a = startInstance();
        b = startInstance();
        baseA = "http://127.0.0.1:" + a.port();
        baseB = "http://127.0.0.1:" + b.port();
        http = HttpClient.newHttpClient();
    }

    @AfterEach
    void stop() {
        try {
            if (a != null) {
                a.stop();
            }
            if (b != null) {
                b.stop();
            }
        } finally {
            System.clearProperty(MASTER_KEY_PROP);
        }
    }

    private CairnApplication.Running startInstance() {
        var cfg = CairnApplication.Config.ofDataSource(cairnDb, 0).adminDialect("mysql");
        cfg.modelProvider = new StoreBackedProvider(
                TestDb.mapper(cairnDb, CairnModelMapper.class),
                TestDb.mapper(cairnDb, CairnModelVersionMapper.class));
        // 策略由库驱动（未配置 = 全拒）：验证配置台保存后另一实例立即生效
        return CairnApplication.start(cfg);
    }

    private static String bizDb(String name) throws Exception {
        String url = "jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1;MODE=MySQL";
        try (Connection c = DriverManager.getConnection(url, "sa", "");
             Statement st = c.createStatement()) {
            st.execute("CREATE SCHEMA IF NOT EXISTS dw");
            st.execute("CREATE TABLE dw.orders (id INT PRIMARY KEY, dept VARCHAR(16), amount INT)");
            st.execute("INSERT INTO dw.orders VALUES (1, 'd1', 10), (2, 'd2', 20)");
            st.execute("CREATE USER IF NOT EXISTS cairn PASSWORD 'pw'");
            st.execute("ALTER USER cairn ADMIN TRUE");
        }
        return url.replace(";DB_CLOSE_DELAY=-1", "");
    }

    private HttpResponse<String> send(String base, String method, String path, String body)
            throws Exception {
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

    private JsonNode query(String base, String roles) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + "/query"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"model\":\"orders\",\"metrics\":[\"revenue\"]}"));
        if (roles != null) {
            b.header("X-Cairn-User", "u1").header("X-Cairn-Roles", roles);
        }
        var r = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return JSON.readTree(r.body());
    }

    private void publishModel(String base) throws Exception {
        assertThat(send(base, "POST", "/api/v1/models",
                "{\"name\":\"orders\",\"description\":\"t\"}").statusCode()).isEqualTo(201);
        String doc = """
                version: "0.3.0.dev0"
                name: orders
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
                      - name: amount
                        expression: {sql: amount}
                        datatype: Decimal
                    metrics:
                      - name: revenue
                        expression: {sql: SUM(amount)}
                        datatype: Decimal
                """;
        var created = send(base, "POST", "/api/v1/models/orders/versions",
                JSON.createObjectNode().put("doc", doc).toString());
        long id = JSON.readTree(created.body()).get("data").get("id").asLong();
        var pub = send(base, "POST", "/api/v1/versions/" + id + "/publish", "{\"by\":\"t\"}");
        assertThat(pub.statusCode()).as(pub.body()).isEqualTo(200);
    }

    private void allowAllPolicy(String base) throws Exception {
        String doc = """
                default: deny
                rules:
                  - name: all
                    effect: allow
                    dataset: orders
                    metrics: [revenue]
                """;
        var saved = send(base, "PUT", "/api/v1/policy",
                JSON.createObjectNode().put("doc", doc).put("rev", 0).put("by", "t").toString());
        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
    }

    private void registerDataSource(String base) throws Exception {
        var created = send(base, "POST", "/api/v1/datasources",
                "{\"name\":\"dw\",\"jdbcUrl\":\"" + bizUrl + "\",\"username\":\"cairn\","
                        + "\"dialect\":\"mysql\",\"password\":\"pw\"}");
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    }

    @Test
    @DisplayName("实例 A 登记数据源 → 实例 B 无需重启即可查询；删除后回到 503")
    void datasourceHotReloadAcrossInstances() throws Exception {
        publishModel(baseA);
        allowAllPolicy(baseA);

        // 两边都没有数据源
        assertThat(query(baseA, "analyst").get("code").asText()).isEqualTo("no_datasource");
        assertThat(query(baseB, "analyst").get("code").asText()).isEqualTo("no_datasource");

        // 只在实例 A 登记
        registerDataSource(baseA);

        // 实例 B 上查询（不重启，不手工调同步）
        var onB = query(baseB, "analyst");
        assertThat(onB.toString()).contains("\"status\":\"executed\"");
        assertThat(onB.get("rows").get(0).get(0).asInt()).isEqualTo(30);

        // 实例 B 的运行态摘要也反映注册表配置
        var list = JSON.readTree(send(baseB, "GET", "/api/v1/datasources", null).body());
        assertThat(list.get("data").get("activeDatasources").toString()).contains("dw");
        assertThat(list.get("data").get("registryDriven").asBoolean()).isTrue();

        // 实例 A 删除 → 实例 B 也回到 503
        assertThat(send(baseA, "DELETE", "/api/v1/datasources/dw", null).statusCode())
                .isEqualTo(200);
        assertThat(query(baseB, "analyst").get("code").asText()).isEqualTo("no_datasource");
    }

    @Test
    @DisplayName("实例 A 保存策略 → 实例 B 立即解除 422 FORBIDDEN；再改回拒绝立即生效")
    void policyHotReloadAcrossInstances() throws Exception {
        publishModel(baseA);
        registerDataSource(baseA);

        // 初始策略全拒（库里未配置）→ 实例 B 查询 422
        var denied = query(baseB, "analyst");
        assertThat(denied.get("reason").asText()).isEqualTo("FORBIDDEN");

        // 在实例 A 保存放行策略
        String allow = """
                default: deny
                rules:
                  - name: analysts
                    effect: allow
                    roles: [analyst]
                    dataset: orders
                    metrics: [revenue]
                """;
        var saved = send(baseA, "PUT", "/api/v1/policy",
                JSON.createObjectNode().put("doc", allow).put("rev", 0).put("by", "t").toString());
        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);

        // 实例 B 上带 analyst 角色查询 → 已放行
        var okB = query(baseB, "analyst");
        assertThat(okB.toString()).contains("\"status\":\"executed\"");

        // 在实例 A 改成只放行 admin → 实例 B 上 analyst 立即恢复 422
        int rev = JSON.readTree(send(baseA, "GET", "/api/v1/policy", null).body())
                .get("data").get("rev").asInt();
        String strict = """
                default: deny
                rules:
                  - name: admins-only
                    effect: allow
                    roles: [admin]
                    dataset: orders
                    metrics: [revenue]
                """;
        assertThat(send(baseA, "PUT", "/api/v1/policy",
                JSON.createObjectNode().put("doc", strict).put("rev", rev).put("by", "t")
                        .toString()).statusCode()).isEqualTo(200);
        var deniedB = query(baseB, "analyst");
        assertThat(deniedB.get("reason").asText()).isEqualTo("FORBIDDEN");
    }

    @Test
    @DisplayName("实例 A 发布本体 → 实例 B 概念列表与生效本体立即同步")
    void ontologyHotReloadAcrossInstances() throws Exception {
        publishModel(baseA);
        registerDataSource(baseA);
        allowAllPolicy(baseA);

        // 在实例 A 建并发布本体（带父子概念）
        assertThat(send(baseA, "POST", "/api/v1/ontologies",
                "{\"name\":\"org\",\"description\":\"t\"}").statusCode()).isEqualTo(201);
        var draft = send(baseA, "POST", "/api/v1/ontologies/org/versions",
                JSON.createObjectNode().put("doc",
                        "ontology:\n  - {concept: Root, type: EntityType}\n").toString());
        long vid = JSON.readTree(draft.body()).get("data").get("id").asLong();
        int rev = JSON.readTree(draft.body()).get("data").get("rev").asInt();
        String ontDoc = """
                ontology:
                  - {concept: Dept, type: EntityType}
                  - {concept: TechDept, type: EntityType, extends: [Dept]}
                """;
        assertThat(send(baseA, "PUT", "/api/v1/ontology-versions/" + vid,
                JSON.createObjectNode().put("doc", ontDoc).put("rev", rev).toString())
                .statusCode()).isEqualTo(200);
        assertThat(send(baseA, "POST", "/api/v1/ontology-versions/" + vid + "/publish", null)
                .statusCode()).isEqualTo(200);

        // 实例 B 无需重启：概念列表显示实例 A 发布的本体与概念
        var conceptsB = JSON.readTree(send(baseB, "GET", "/api/v1/concepts", null).body());
        assertThat(conceptsB.get("data").get("concepts").toString()).contains("TechDept");
        assertThat(conceptsB.get("data").get("empty").asBoolean()).isFalse();
        assertThat(conceptsB.get("data").get("concepts").toString()).contains("Dept");

        var listB = JSON.readTree(send(baseB, "GET", "/api/v1/ontologies", null).body());
        assertThat(listB.get("data").get("activeOntologyName").asText()).isEqualTo("org");
    }

    @Test
    @DisplayName("实例 A 发布模型新版本 → 实例 B 的下一次查询即使用新版本定义")
    void modelVersionVisibleAcrossInstances() throws Exception {
        allowAllPolicy(baseA);
        registerDataSource(baseA);
        publishModel(baseA);
        var before = query(baseB, "analyst");
        assertThat(before.toString()).contains("\"status\":\"executed\"");
        assertThat(before.get("rows").get(0).get(0).asInt()).isEqualTo(30);

        // 在实例 A 发布新版本：revenue = SUM(amount) * 10
        String doc2 = """
                version: "0.3.0.dev0"
                name: orders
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
                      - name: amount
                        expression: {sql: amount}
                        datatype: Decimal
                    metrics:
                      - name: revenue
                        expression: {sql: SUM(amount) * 10}
                        datatype: Decimal
                """;
        var created = send(baseA, "POST", "/api/v1/models/orders/versions",
                JSON.createObjectNode().put("doc", doc2).toString());
        long id = JSON.readTree(created.body()).get("data").get("id").asLong();
        assertThat(send(baseA, "POST", "/api/v1/versions/" + id + "/publish",
                "{\"by\":\"t\"}").statusCode()).isEqualTo(200);

        // 实例 B 下一次查询直接用新版本，无需重启
        var after = query(baseB, "analyst");
        assertThat(after.toString()).contains("\"status\":\"executed\"");
        assertThat(after.get("rows").get(0).get(0).asInt()).isEqualTo(300);
    }

    @Test
    @DisplayName("库里策略损坏（rev 变了但规则解析不了）→ 其他实例 fail-closed 为全拒，不保留旧策略")
    void corruptPolicyFailsClosed() throws Exception {
        allowAllPolicy(baseA);
        publishModel(baseA);
        registerDataSource(baseA);
        assertThat(query(baseB, "analyst").toString()).contains("\"status\":\"executed\"");

        // 模拟库里的规则被改坏并推进 rev（绕过配置台校验的运维事故）
        try (Connection c = cairnDb.getConnection();
             Statement st = c.createStatement()) {
            st.execute("UPDATE cairn_policy_rule SET effect = 'bogus'");
            st.execute("UPDATE cairn_access_policy SET rev = rev + 1 WHERE id = 1");
        }

        // 实例 B 触发同步：加载失败 → 查询侧换全拒（不是保留旧的放行策略）
        var denied = query(baseB, "analyst");
        assertThat(denied.get("reason").asText()).isEqualTo("FORBIDDEN");
    }
}
