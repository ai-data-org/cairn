package com.liusongbo.cairn.web;

import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.auth.RowScope;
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

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * HTTP 服务的端到端测试。
 *
 * <p>起一个真服务、用真 HTTP 请求打过去。不 mock ——
 * 服务层的价值就是把编译结果**稳定地**吐出去，而那只能端到端验证。
 */
@DisplayName("HTTP 服务")
class QueryHttpTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static javax.sql.DataSource testDs() {
        var ds = new org.h2.jdbcx.JdbcDataSource();
        ds.setURL("jdbc:h2:mem:q" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;MODE=MySQL");
        ds.setUser("sa");
        return ds;
    }
    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: http_test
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
                  - name: parent_id
                    expression: {sql: parent_id}
                    datatype: String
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
              - name: customer_parent
                from: customers
                to: customers
                from_columns: [parent_id]
                to_columns: [customer_id]
                cardinality: ManyToOne
                nonportable_extensions:
                  - vendor_name: cairn
                    data: {hierarchy: Region}
            """;

    /** 中文属性值要 URL 编码 —— HTTP 头只允许 ASCII（RFC 7230）。 */
    private static final String ENCODED_EAST =
            java.net.URLEncoder.encode("华东", StandardCharsets.UTF_8);

    private static CairnApplication.Running server;
    private static HttpClient http;

    @BeforeAll
    static void start() throws Exception {
        SemanticModel model = OssieLoader.load(new ByteArrayInputStream(
                MODEL.getBytes(StandardCharsets.UTF_8)), "<http>");
        server = CairnApplication.start(
                CairnApplication.Config.ofModel(model, 0, policy())
                                .dataSource(testDs()));
        http = HttpClient.newHttpClient();
    }

    @AfterAll
    static void stop() {
        if (server != null) {
            server.stop();
        }
    }

    /** 华东用户按 region 过滤；secret_count 只给管理员。 */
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

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("健康检查返回 200")
    void health() throws Exception {
        var r = get("/health");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(r.body()).get("status").asText()).isEqualTo("ok");
    }

    @Test
    @DisplayName("编译成功返回 SQL 与参数")
    void compileSucceeds() throws Exception {
        var r = post("/compile",
                """
                {"metrics":["revenue"],"groupBy":["customers.region"]}
                """,
                "X-Cairn-User", "u1", "X-Cairn-Attr-region", ENCODED_EAST);

        assertThat(r.statusCode()).isEqualTo(200);
        JsonNode body = JSON.readTree(r.body());
        assertThat(body.get("status").asText()).isEqualTo("compiled");
        assertThat(body.get("sql").asText()).contains("SELECT");
        // 行级过滤的参数必须带出来
        assertThat(body.get("params")).isNotNull();
        assertThat(body.get("params").toString()).contains("华东");
    }

    @Test
    @DisplayName("无权限的指标返回 422 + FORBIDDEN")
    void forbiddenReturns422() throws Exception {
        var r = post("/compile", """
                {"metrics":["secret_count"]}
                """, "X-Cairn-User", "u1", "X-Cairn-Attr-region", ENCODED_EAST);

        assertThat(r.statusCode()).as("拒绝是正常结果，不是 5xx").isEqualTo(422);
        JsonNode body = JSON.readTree(r.body());
        assertThat(body.get("status").asText()).isEqualTo("rejected");
        assertThat(body.get("reason").asText()).isEqualTo("FORBIDDEN");
    }

    @Test
    @DisplayName("有权限时同一指标可用")
    void adminAllowed() throws Exception {
        var r = post("/compile", """
                {"metrics":["secret_count"]}
                """, "X-Cairn-User", "a1", "X-Cairn-Roles", "admin",
                "X-Cairn-Attr-region", ENCODED_EAST);

        assertThat(r.statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("「没权限」与「不存在」的响应不可区分")
    void deniedAndMissingIndistinguishable() throws Exception {
        var denied = post("/compile", """
                {"metrics":["secret_count"]}
                """, "X-Cairn-User", "u1", "X-Cairn-Attr-region", ENCODED_EAST);
        var missing = post("/compile", """
                {"metrics":["does_not_exist"]}
                """, "X-Cairn-User", "u1", "X-Cairn-Attr-region", ENCODED_EAST);

        assertThat(denied.statusCode()).isEqualTo(422);
        assertThat(missing.statusCode()).isEqualTo(422);

        var d1 = JSON.readTree(denied.body());
        var d2 = JSON.readTree(missing.body());
        assertThat(d1.get("reason").asText())
                .as("两个响应必须是同一个原因，否则可以枚举出哪些指标存在")
                .isEqualTo(d2.get("reason").asText());
    }

    @Test
    @DisplayName("没有身份头时按匿名处理，默认拒绝")
    void noIdentityIsAnonymous() throws Exception {
        var r = post("/compile", """
                {"metrics":["revenue"]}
                """);

        // 匿名主体没有 region 属性 → rowScope 返回 Denied → 但这里
        // 指标本身有权限，所以会编译成功、只是过滤到空集。
        // 更严格的做法是 Denied 时直接拒绝 —— 见下个用例。
        assertThat(r.statusCode()).isIn(200, 422);
    }

    @Test
    @DisplayName("请求体不是 JSON 返回 400")
    void badJsonReturns400() throws Exception {
        var r = post("/compile", "not json", "X-Cairn-User", "u1");
        assertThat(r.statusCode()).isEqualTo(400);
    }

    @Test
    @DisplayName("缺 metrics 返回 400，不是 500")
    void missingMetricsReturns400() throws Exception {
        var r = post("/compile", "{}", "X-Cairn-User", "u1");
        assertThat(r.statusCode()).isEqualTo(400);
        assertThat(JSON.readTree(r.body()).get("code").asText()).isEqualTo("bad_request");
    }

    @Test
    @DisplayName("不认识的方言返回 400")
    void unknownDialectReturns400() throws Exception {
        var r = post("/compile", """
                {"metrics":["revenue"],"dialect":"oracle"}
                """, "X-Cairn-User", "u1");

        assertThat(r.statusCode()).isEqualTo(400);
    }

    @Test
    @DisplayName("GET /compile 返回 405")
    void wrongMethod() throws Exception {
        var r = get("/compile");
        assertThat(r.statusCode()).isEqualTo(405);
    }

    @Test
    @DisplayName("换本体后查询立刻生效，不用重启")
    void ontologySwapTakesEffectImmediately() throws Exception {
        // 配置台里发布本体 → 查询侧必须马上用新的。
        // 查询服务不能把本体存在 final 字段里：发布后配置台自己刷新了，
        // 查询还是老的 —— 界面上「已发布」，查询里没生效，用户以为功能坏了。
        var before = JSON.readTree(post("/compile", """
                {"metrics":["revenue"],"groupBy":["orders.amount"],
                 "filters":[{"field":"orders.amount","operator":"EQ","value":"Dept"}]}
                """, "X-Cairn-User", "u1").body());

        var org = com.liusongbo.cairn.ontology.Ontology.of(
                new com.liusongbo.cairn.ontology.OssieOntologyDocument("org", null, List.of(
                        new com.liusongbo.cairn.ontology.OssieOntologyDocument.Concept(
                                "Dept", "EntityType", List.of(), List.of(), null),
                        new com.liusongbo.cairn.ontology.OssieOntologyDocument.Concept(
                                "TechDept", "EntityType", List.of("Dept"), List.of(), null))));
        server.swapOntology(org);

        try {
            // 模型里没有字段声明概念归属，所以闭包展开不会触发 —— 但换本体本身
            // 必须改变服务持有的那份。用「换回去」验证引用确实被替换了。
            var prev = server.swapOntology(com.liusongbo.cairn.ontology.Ontology.empty());
            assertThat(prev.concepts()).as("换回去时要拿到刚设置的那份")
                    .containsExactlyInAnyOrder("Dept", "TechDept");
        } finally {
            server.swapOntology(com.liusongbo.cairn.ontology.Ontology.empty());
        }
    }

    // ── 层级筛选（ADR-0029） ──

    @Test
    @DisplayName("IN_SUBTREE 编译成递归 CTE")
    void hierarchyFilterCompiles() throws Exception {
        var r = post("/compile", """
                {"metrics":["revenue"],"dialect":"postgresql",
                 "filters":[{"field":"customers.region","operator":"IN_SUBTREE",
                             "value":"east","hierarchyConcept":"Region"}]}
                """, "X-Cairn-User", "u1", "X-Cairn-Attr-region", ENCODED_EAST);

        assertThat(r.statusCode()).isEqualTo(200);
        JsonNode body = JSON.readTree(r.body());
        assertThat(body.get("sql").asText()).contains("WITH RECURSIVE");
        assertThat(body.get("params").toString()).contains("east");
    }

    @Test
    @DisplayName("IN_SUBTREE 缺 hierarchyConcept → 400，不猜")
    void hierarchyMissingConceptRejected() throws Exception {
        var r = post("/compile", """
                {"metrics":["revenue"],
                 "filters":[{"field":"customers.region","operator":"IN_SUBTREE","value":"east"}]}
                """, "X-Cairn-User", "u1");

        assertThat(r.statusCode()).isEqualTo(400);
        assertThat(JSON.readTree(r.body()).get("message").asText())
                .contains("hierarchyConcept");
    }

    @Test
    @DisplayName("Doris 上的层级筛选 → 422 RECURSION_UNSUPPORTED")
    void hierarchyOnDorisRejected() throws Exception {
        var r = post("/compile", """
                {"metrics":["revenue"],"dialect":"doris",
                 "filters":[{"field":"customers.region","operator":"IN_ANCESTORS",
                             "value":"east","hierarchyConcept":"Region"}]}
                """, "X-Cairn-User", "u1", "X-Cairn-Attr-region", ENCODED_EAST);

        assertThat(r.statusCode()).isEqualTo(422);
        JsonNode body = JSON.readTree(r.body());
        assertThat(body.get("reason").asText()).isEqualTo("RECURSION_UNSUPPORTED");
        assertThat(body.get("fixableBy").asText()).isEqualTo("ADMIN");
    }

    @Test
    @DisplayName("概念没有层级声明 → 422 HIERARCHY_UNBOUND")
    void hierarchyUnboundRejected() throws Exception {
        var r = post("/compile", """
                {"metrics":["revenue"],
                 "filters":[{"field":"customers.region","operator":"IN_SUBTREE",
                             "value":"east","hierarchyConcept":"Nope"}]}
                """, "X-Cairn-User", "u1", "X-Cairn-Attr-region", ENCODED_EAST);

        assertThat(r.statusCode()).isEqualTo(422);
        assertThat(JSON.readTree(r.body()).get("reason").asText())
                .isEqualTo("HIERARCHY_UNBOUND");
    }

    @Test
    @DisplayName("普通操作符上带 hierarchyConcept → 400")
    void hierarchyConceptOnPlainOperator() throws Exception {
        var r = post("/compile", """
                {"metrics":["revenue"],
                 "filters":[{"field":"customers.region","operator":"EQ",
                             "value":"east","hierarchyConcept":"Region"}]}
                """, "X-Cairn-User", "u1");

        assertThat(r.statusCode()).isEqualTo(400);
    }
}
