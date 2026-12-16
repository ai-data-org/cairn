package com.liusongbo.cairn.web;

import com.liusongbo.cairn.exec.DataSourceConfig;
import com.liusongbo.cairn.exec.DataSources;
import com.liusongbo.cairn.exec.QueryRunner;
import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.auth.RowScope;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.Metric;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code /query} 的端到端测试：编译 + 在真 MySQL 上执行。
 *
 * <h2>验证什么</h2>
 *
 * <p>这里第一次让服务**碰到真实数据**。要确认的不只是「能返回行」，
 * 而是前面所有保证在执行路径上依然成立：
 *
 * <ul>
 *   <li>行级权限过滤后，返回的**只有该看的行**</li>
 *   <li>拒绝编译的查询不会被执行（不会先跑再拒）</li>
 *   <li>截断是显式告知的</li>
 *   <li>没配数据源时 /query 返回 503，而不是 500</li>
 * </ul>
 *
 * <p>没有 MySQL 时整组跳过 —— 与 cairn-common-exec 的做法一致（ADR-0005）。
 */
@DisplayName("/query 端到端")
@EnabledIf("mysqlAvailable")
class QueryEndpointTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static javax.sql.DataSource testDs() {
        var ds = new org.h2.jdbcx.JdbcDataSource();
        ds.setURL("jdbc:h2:mem:q" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;MODE=MySQL");
        ds.setUser("sa");
        return ds;
    }
    private static final String URL = System.getProperty("cairn.test.mysql.jdbc",
            "jdbc:mysql://127.0.0.1:3306/chatdata_eval?allowPublicKeyRetrieval=true&useSSL=false");
    private static final String USER = System.getProperty("cairn.test.mysql.user", "root");
    private static final String PASS = System.getProperty("cairn.test.mysql.password", "root");

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: query_test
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
            relationships:
              - name: order_to_customer
                from: orders
                to: customers
                from_columns: [customer_id]
                to_columns: [customer_id]
                cardinality: ManyToOne
            """;

    private static CairnApplication.Running server;
    private static HttpClient http;

    static boolean mysqlAvailable() {
        try (Connection c = DriverManager.getConnection(URL, USER, PASS)) {
            return c.isValid(2);
        } catch (SQLException e) {
            System.err.println("[/query 测试跳过] 连不上 MySQL:" + e.getMessage());
            return false;
        }
    }

    @BeforeAll
    static void start() throws Exception {
        seed();

        SemanticModel model = OssieLoader.load(new ByteArrayInputStream(
                MODEL.getBytes(StandardCharsets.UTF_8)), "<query>");

        // 表在默认库里，没有点号 → 数据源名是 source 本身
        var sources = new DataSources(List.of(new DataSourceConfig(
                "fact_orders", SqlDialect.MYSQL, URL, USER, PASS, 4)));
        var runner = new QueryRunner(sources);

        server = CairnApplication.start(
                CairnApplication.Config.ofModel(model, 0, policy())
                                .dataSource(testDs()).runner(runner));
        http = HttpClient.newHttpClient();
    }

    @AfterAll
    static void stop() {
        if (server != null) {
            server.stop();
        }
    }

    /**
     * 数据源名要与 source 的前缀对上。
     *
     * <p>模型里 source 是 {@code fact_orders}（没有库名），
     * 所以数据源名也是 {@code fact_orders}。多个 dataset 用同一个 source 时
     * 会映射到同一个数据源 —— 这是对的，它们本来就在同一个库。
     */
    private static void seed() throws Exception {
        try (Connection c = DriverManager.getConnection(URL, USER, PASS);
             Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS fact_orders");
            s.execute("DROP TABLE IF EXISTS dim_customers");
            s.execute("""
                    CREATE TABLE dim_customers (
                      customer_id VARCHAR(16) PRIMARY KEY,
                      region      VARCHAR(16) NOT NULL
                    )
                    """);
            s.execute("""
                    CREATE TABLE fact_orders (
                      order_id    VARCHAR(16) PRIMARY KEY,
                      customer_id VARCHAR(16) NOT NULL,
                      amount      DECIMAL(10,2) NOT NULL
                    )
                    """);
            s.execute("""
                    INSERT INTO dim_customers VALUES ('c1','华东'), ('c2','华北')
                    """);
            s.execute("""
                    INSERT INTO fact_orders VALUES
                      ('o1','c1',100.00), ('o2','c1',50.00), ('o3','c2',30.00)
                    """);
        }
    }

    /** 华东用户只能看华东；secret_count 只给管理员。 */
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

    // ────────────────────────────────────────────────────────

    private HttpResponse<String> post(String path, String body, String... headers)
            throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static final String EAST =
            java.net.URLEncoder.encode("华东", StandardCharsets.UTF_8);

    @Test
    @DisplayName("按区域汇总营收：返回真实数据")
    void queryReturnsRows() throws Exception {
        var r = post("/query", """
                {"metrics":["revenue"],"groupBy":["customers.region"],"dialect":"mysql"}
                """, "X-Cairn-User", "u1", "X-Cairn-Attr-region", EAST);

        assertThat(r.statusCode()).isEqualTo(200);
        JsonNode body = JSON.readTree(r.body());
        assertThat(body.get("status").asText()).isEqualTo("executed");
        assertThat(body.get("columns")).isNotNull();
        assertThat(body.get("rows").size()).isEqualTo(1);
        assertThat(body.get("truncated").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("/query 的响应带证据包 —— 这个数字凭什么对")
    void queryCarriesEvidence() throws Exception {
        var r = post("/query", """
                {"metrics":["revenue"],"groupBy":["customers.region"],"dialect":"mysql"}
                """, "X-Cairn-User", "u1", "X-Cairn-Attr-region", EAST);

        JsonNode body = JSON.readTree(r.body());
        JsonNode ev = body.get("evidence");
        assertThat(ev).as("执行成功却不给证据，调用方没法判断数字可不可信").isNotNull();
        assertThat(ev.get("checks").size()).isGreaterThan(0);

        // 每条判定都要有依据
        ev.get("checks").forEach(c -> {
            assertThat(c.get("name").asText()).isNotBlank();
            assertThat(c.get("detail").asText()).isNotBlank();
        });

        // 行级收窄必须如实出现在证据里 —— 华东用户拿到的是子集，
        // 这一点不能只活在策略配置里
        boolean disclosed = false;
        for (JsonNode sc : ev.get("rowScopes")) {
            if (sc.get("limited").asBoolean(true)) {
                disclosed = true;
                assertThat(sc.get("filters").size()).isGreaterThan(0);
            }
        }
        assertThat(disclosed)
                .as("行级收窄了却不在证据里说，用户会以为这是全量:" + ev.get("rowScopes"))
                .isTrue();
    }

    @Test
    @DisplayName("行级权限生效：华东用户只拿到华东的数")
    void rowPolicyAppliesToResults() throws Exception {
        var r = post("/query", """
                {"metrics":["revenue"],"groupBy":["customers.region"],"dialect":"mysql"}
                """, "X-Cairn-User", "u1", "X-Cairn-Attr-region", EAST);

        JsonNode rows = JSON.readTree(r.body()).get("rows");
        assertThat(rows.size())
                .as("华东用户只该看到一行（华东）:" + rows)
                .isEqualTo(1);

        // 行里应当只有华东的那 150
        JsonNode row = rows.get(0);
        var values = new java.util.ArrayList<String>();
        row.forEach(v -> values.add(v.asText()));
        assertThat(values).contains("华东");
    }

    @Test
    @DisplayName("华北用户拿到的是华北的数，不是华东的")
    void differentPrincipalDifferentData() throws Exception {
        var north = java.net.URLEncoder.encode("华北", StandardCharsets.UTF_8);
        var r = post("/query", """
                {"metrics":["revenue"],"groupBy":["customers.region"],"dialect":"mysql"}
                """, "X-Cairn-User", "u2", "X-Cairn-Attr-region", north);

        var values = new java.util.ArrayList<String>();
        JSON.readTree(r.body()).get("rows").get(0).forEach(v -> values.add(v.asText()));
        assertThat(values).contains("华北");
    }

    @Test
    @DisplayName("无权限的指标根本不会被执行")
    void deniedNeverExecutes() throws Exception {
        var r = post("/query", """
                {"metrics":["secret_count"],"dialect":"mysql"}
                """, "X-Cairn-User", "u1", "X-Cairn-Attr-region", EAST);

        // 拒绝编译 → 422，不会有 rows 字段
        assertThat(r.statusCode()).isEqualTo(422);
        JsonNode body = JSON.readTree(r.body());
        assertThat(body.get("status").asText()).isEqualTo("rejected");
        assertThat(body.has("rows")).isFalse();
    }

    @Test
    @DisplayName("无分组的空结果：SQL 返回一行 NULL，不是零行")
    void emptyResultWithoutGroupByReturnsOneNullRow() throws Exception {
        // 这测的是一条容易被误解的 SQL 语义：
        //   SELECT SUM(amount) FROM t WHERE 1=0  →  一行，值为 NULL
        // 而不是零行。所以「查不到数据」与「返回零行」不是一回事。
        // 调用方要判断的是「值是否为 null」，不是「有没有行」。
        var r = post("/query", """
                {"metrics":["revenue"],"dialect":"mysql",
                 "filters":[{"field":"orders.order_id","operator":"EQ","value":"no-such-order"}]}
                """, "X-Cairn-User", "u1", "X-Cairn-Attr-region", EAST);

        assertThat(r.statusCode()).isEqualTo(200);
        JsonNode body = JSON.readTree(r.body());
        assertThat(body.get("rows").size()).isEqualTo(1);
        assertThat(body.get("rows").get(0).get(0).isNull())
                .as("空集的 SUM 是 NULL，这是一行不是零行")
                .isTrue();
        assertThat(body.get("truncated").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("有分组的空结果才是零行")
    void emptyResultWithGroupByReturnsNoRows() throws Exception {
        var r = post("/query", """
                {"metrics":["revenue"],"groupBy":["customers.region"],"dialect":"mysql",
                 "filters":[{"field":"orders.order_id","operator":"EQ","value":"no-such-order"}]}
                """, "X-Cairn-User", "u1", "X-Cairn-Attr-region", EAST);

        assertThat(r.statusCode()).isEqualTo(200);
        JsonNode body = JSON.readTree(r.body());
        assertThat(body.get("rows").size()).isZero();
    }

    @Test
    @DisplayName("没配数据源时 /query 返回 503，不是 500")
    void noDatasourceReturns503() throws Exception {
        SemanticModel model = OssieLoader.load(new ByteArrayInputStream(
                MODEL.getBytes(StandardCharsets.UTF_8)), "<query>");
        var noExec = CairnApplication.start(
                CairnApplication.Config.ofModel(model, 0, policy())
                                .dataSource(testDs()));

        try (var client = HttpClient.newHttpClient()) {
            var r = client.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + noExec.port() + "/query"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"metrics\":[\"revenue\"]}"))
                    .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            assertThat(r.statusCode()).isEqualTo(503);
            assertThat(JSON.readTree(r.body()).get("code").asText()).isEqualTo("no_datasource");
        } finally {
            noExec.stop();
        }
    }

    @Test
    @DisplayName("/query 不接受任意 SQL")
    void noArbitrarySql() throws Exception {
        // 传一个 sql 字段 —— 应当被当成缺 metrics 的请求拒绝
        var r = post("/query", """
                {"sql":"SELECT * FROM fact_orders"}
                """, "X-Cairn-User", "u1");

        assertThat(r.statusCode()).isEqualTo(400);
        assertThat(JSON.readTree(r.body()).get("code").asText()).isEqualTo("bad_request");
    }

    @Test
    @DisplayName("不认识的顶层键报 400，不静默忽略")
    void unknownTopLevelKeyRejected() throws Exception {
        // 之前多传的键被丢掉。`where` 是很多人对 filters 的第一直觉 ——
        // 丢掉它意味着**没有任何筛选**，用户拿到的数据比他以为的多。
        var r = post("/query", """
                {"metrics":["revenue"],"where":[{"field":"orders.order_id","operator":"EQ","value":"o1"}]}
                """, "X-Cairn-User", "u1", "X-Cairn-Attr-region", EAST);

        assertThat(r.statusCode()).isEqualTo(400);
        var body = JSON.readTree(r.body());
        assertThat(body.get("code").asText()).isEqualTo("bad_request");
        assertThat(body.get("message").asText())
                .as("报错要指出是哪个键、允许哪些键")
                .contains("where")
                .contains("filters");
    }

    @Test
    @DisplayName("筛选条件里塞 concept 键会被拒绝，而不是静默不展开")
    void unknownFilterKeyRejected() throws Exception {
        // 实测踩过：写 {"field": "...", "operator": "EQ", "value": "x", "concept": "Dept"}，
        // 心想「按概念筛」。concept 被丢弃，条件照常生效但**没做闭包展开** ——
        // SQL 里就是 `= 'x'`，用户拿到的是全量数据。
        var r = post("/query", """
                {"metrics":["revenue"],"groupBy":["customers.region"],
                 "filters":[{"field":"customers.region","operator":"EQ",
                             "value":"华东","concept":"Dept"}]}
                """, "X-Cairn-User", "u1", "X-Cairn-Attr-region", EAST);

        assertThat(r.statusCode()).isEqualTo(400);
        assertThat(JSON.readTree(r.body()).get("message").asText())
                .as("要告诉用户概念闭包靠 value 写概念名触发")
                .contains("concept")
                .contains("value");
    }
}
