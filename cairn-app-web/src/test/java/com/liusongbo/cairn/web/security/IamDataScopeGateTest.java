package com.liusongbo.cairn.web.security;

import com.liusongboyy.iam.client.IamDataScopeClient;
import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.auth.RowScope;
import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.ir.TimeGrain;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * IAM DATA 维度桥接（阶段 4）：starts_with / eq / in 映射、多组织前缀 OR、
 * 以及 403 / 5xx / 字段缺失一律拒绝（fail-closed）。
 */
@DisplayName("IAM 数据范围桥接")
class IamDataScopeGateTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: org_scope
            datasets:
              - name: orders
                source: orders
                primary_key: [order_id]
                fields:
                  - name: order_id
                    expression: {sql: order_id}
                  - name: org_code_path
                    expression: {sql: org_code_path}
                    datatype: String
                  - name: region
                    expression: {sql: region}
                    datatype: String
                metrics:
                  - name: revenue
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
              - name: customers
                source: customers
                primary_key: [customer_id]
                fields:
                  - name: customer_id
                    expression: {sql: customer_id}
                  - name: owner
                    expression: {sql: owner}
                    datatype: String
            """;

    private HttpServer fakeIam;
    private SemanticModel model;
    private volatile int status = 200;
    private volatile String response = "{\"field\":\"org_code_path\",\"operator\":\"starts_with\","
            + "\"values\":[\"/HQ/华东/\",\"/HQ/华南/\"]}";
    private final java.util.concurrent.atomic.AtomicReference<String> lastScopeQuery =
            new java.util.concurrent.atomic.AtomicReference<>();

    private final Principal alice = new Principal("alice", Set.of("analyst"), Map.of());

    @BeforeEach
    void setUp() throws Exception {
        model = OssieLoader.load(new ByteArrayInputStream(
                MODEL.getBytes(StandardCharsets.UTF_8)), "<scope>");
        fakeIam = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeIam.createContext("/oauth2/token", ex -> {
            byte[] json = "{\"access_token\":\"svc-token\",\"token_type\":\"Bearer\",\"expires_in\":300}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, json.length);
            ex.getResponseBody().write(json);
            ex.close();
        });
        fakeIam.createContext("/iam/data-scope", ex -> {
            lastScopeQuery.set(ex.getRequestURI().getRawQuery());
            if (status != 200) {
                ex.sendResponseHeaders(status, -1);
                ex.close();
                return;
            }
            byte[] json = response.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, json.length);
            ex.getResponseBody().write(json);
            ex.close();
        });
        fakeIam.start();
    }

    @AfterEach
    void tearDown() {
        if (fakeIam != null) {
            fakeIam.stop(0);
        }
    }

    private IamDataScopeGate gate(Map<String, String> mapping) {
        var client = new IamDataScopeClient("http://127.0.0.1:" + fakeIam.getAddress().getPort(),
                "cairn-resource-server", "secret");
        return new IamDataScopeGate(client, mapping);
    }

    private static MetricQuery revenueQuery() {
        return new MetricQuery(List.of("revenue"), List.of(), List.of(), TimeGrain.DAY, null);
    }

    @Test
    @DisplayName("starts_with 多值 → STARTS_WITH 列表条件；未映射的数据集不调用 IAM")
    void startsWithMultiValue() {
        var gate = gate(Map.of("orders", "order.data.orgScope"));

        assertThat(gate.check(model, revenueQuery(), alice)).isNull();
        assertThat(lastScopeQuery.get()).contains("dimension=order.data.orgScope")
                .contains("username=alice");

        RowScope scope = gate.decorate().apply(Policies.open())
                .rowScope(alice, model, model.dataset("orders").orElseThrow());
        assertThat(scope).isInstanceOf(RowScope.Restricted.class);
        var f = ((RowScope.Restricted) scope).filters().get(0);
        assertThat(f.field()).isEqualTo("orders.org_code_path");
        assertThat(f.operator()).isEqualTo(Filter.Operator.STARTS_WITH);
        var list = (Filter.Value.List) f.value();
        assertThat(list.items()).hasSize(2);
        assertThat(((Filter.Value.Text) list.items().get(0)).value()).isEqualTo("/HQ/华东/");
    }

    @Test
    @DisplayName("eq（SELF）→ EQ 单值；in → IN 列表")
    void eqAndInOperators() {
        var gate = gate(Map.of("orders", "order.data.orgScope"));

        response = "{\"field\":\"owner\",\"operator\":\"eq\",\"values\":[\"alice\"]}";
        RowScope eqScope = gate.decorate().apply(Policies.open())
                .rowScope(alice, model, model.dataset("customers").orElseThrow());
        // customers 没映射 → 不查 IAM，保持原策略 Unrestricted
        assertThat(eqScope).isInstanceOf(RowScope.Unrestricted.class);

        var gate2 = gate(Map.of("customers", "cust.data.selfScope"));
        RowScope scope = gate2.decorate().apply(Policies.open())
                .rowScope(alice, model, model.dataset("customers").orElseThrow());
        var f = ((RowScope.Restricted) scope).filters().get(0);
        assertThat(f.operator()).isEqualTo(Filter.Operator.EQ);
        assertThat(f.value()).isEqualTo(Filter.Value.text("alice"));

        var gate3 = gate(Map.of("orders", "order.data.orgIdScope"));
        response = "{\"field\":\"org_code_path\",\"operator\":\"in\",\"values\":[\"east\",\"south\"]}";
        RowScope inScope = gate3.decorate().apply(Policies.open())
                .rowScope(alice, model, model.dataset("orders").orElseThrow());
        var inF = ((RowScope.Restricted) inScope).filters().get(0);
        assertThat(inF.operator()).isEqualTo(Filter.Operator.IN);
        assertThat(((Filter.Value.List) inF.value()).items()).hasSize(2);
    }

    @Test
    @DisplayName("字段按表达式匹配：IAM 返回的业务列名 org_code_path 对上模型字段")
    void matchesFieldByExpression() {
        var gate = gate(Map.of("orders", "order.data.orgScope"));
        response = "{\"field\":\"o.org_code_path\",\"operator\":\"starts_with\",\"values\":[\"/HQ/\"]}";
        RowScope scope = gate.decorate().apply(Policies.open())
                .rowScope(alice, model, model.dataset("orders").orElseThrow());
        var f = ((RowScope.Restricted) scope).filters().get(0);
        assertThat(f.field()).isEqualTo("orders.org_code_path");
    }

    @Test
    @DisplayName("★ IAM 403 → 查询被拒绝（403 scope_denied），策略包装层返回 Denied")
    void forbiddenDenies() {
        status = 403;
        var gate = gate(Map.of("orders", "order.data.orgScope"));

        var err = gate.check(model, revenueQuery(), alice);
        assertThat(err).isNotNull();
        assertThat(err.get("code").asText()).isEqualTo("scope_denied");
        assertThat(err.get("message").asText()).contains("order.data.orgScope");

        RowScope scope = gate.decorate().apply(Policies.open())
                .rowScope(alice, model, model.dataset("orders").orElseThrow());
        assertThat(scope.deniesEverything())
                .as("IAM 拒绝范围时绝不能退化成不过滤")
                .isTrue();
    }

    @Test
    @DisplayName("★ IAM 500 / 空范围 / 未知操作符 / 字段不存在 → 一律拒绝（fail-closed）")
    void failuresDeny() {
        var gate = gate(Map.of("orders", "order.data.orgScope"));

        status = 500;
        assertThat(gate.check(model, revenueQuery(), alice)).isNotNull();

        status = 200;
        response = "{\"field\":\"org_code_path\",\"operator\":\"starts_with\",\"values\":[]}";
        assertThat(gate.check(model, revenueQuery(), alice)).isNotNull();

        response = "{\"field\":\"org_code_path\",\"operator\":\"between\",\"values\":[\"x\"]}";
        assertThat(gate.check(model, revenueQuery(), alice)).isNotNull();

        response = "{\"field\":\"no_such_col\",\"operator\":\"starts_with\",\"values\":[\"/HQ/\"]}";
        assertThat(gate.check(model, revenueQuery(), alice)).isNotNull();

        response = "{\"field\":\"org_code_path\",\"operator\":\"eq\",\"values\":[\"a\",\"b\"]}";
        assertThat(gate.check(model, revenueQuery(), alice)).isNotNull();
    }

    @Test
    @DisplayName("与原策略取交集（AND）：原策略 Restricted + IAM 范围 → 两个条件都在")
    void intersectsWithBasePolicy() {
        var gate = gate(Map.of("orders", "order.data.orgScope"));
        response = "{\"field\":\"org_code_path\",\"operator\":\"starts_with\",\"values\":[\"/HQ/华东/\"]}";

        AccessPolicy base = new AccessPolicy() {
            @Override
            public Verdict canUseMetric(Principal p, SemanticModel m, com.liusongbo.cairn.spec.model.Metric metric) {
                return Verdict.ALLOW;
            }

            @Override
            public Verdict canUseDataset(Principal p, SemanticModel m, com.liusongbo.cairn.spec.model.Dataset d) {
                return Verdict.ALLOW;
            }

            @Override
            public RowScope rowScope(Principal p, SemanticModel m, com.liusongbo.cairn.spec.model.Dataset d) {
                return new RowScope.Restricted(List.of(new Filter("orders.region",
                        Filter.Operator.EQ, Filter.Value.text("上海"))));
            }
        };

        RowScope scope = gate.decorate().apply(base)
                .rowScope(alice, model, model.dataset("orders").orElseThrow());
        var filters = ((RowScope.Restricted) scope).filters();
        assertThat(filters).hasSize(2);
        assertThat(filters.get(0).field()).isEqualTo("orders.region");
        assertThat(filters.get(1).operator()).isEqualTo(Filter.Operator.STARTS_WITH);

        // 原策略 Denied → 保持 Denied，不必再问 IAM
        AccessPolicy denied = Policies.denyAll();
        assertThat(gate.decorate().apply(denied)
                .rowScope(alice, model, model.dataset("orders").orElseThrow()).deniesEverything()).isTrue();
    }

    @Test
    @DisplayName("查询没有触及映射的数据集（只查 customers）→ 不调用 IAM")
    void untouchedDatasetSkipsIam() {
        var gate = gate(Map.of("orders", "order.data.orgScope"));
        var q = new MetricQuery(List.of("revenue"), List.of("customers.customer_id"),
                List.of(), TimeGrain.DAY, null);
        // revenue 属于 orders，所以仍会触及 orders
        assertThat(gate.check(model, q, alice)).isNull();

        var gateNoRevenue = gate(Map.of("customers", "cust.data.scope"));
        lastScopeQuery.set(null);
        assertThat(gateNoRevenue.check(model, revenueQuery(), alice)).isNull();
        assertThat(lastScopeQuery.get()).as("映射的是 customers，查 orders 不应调用 IAM").isNull();
    }
}
