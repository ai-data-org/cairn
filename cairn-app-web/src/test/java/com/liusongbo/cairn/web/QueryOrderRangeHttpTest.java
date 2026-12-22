package com.liusongbo.cairn.web;

import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * HTTP 端点的 {@code orderBy} 与 {@code timeRange}：请求体解析（400）、
 * 编译拒绝（422）与响应里 plan 的回显。
 */
@DisplayName("HTTP 服务：orderBy 与 timeRange")
class QueryOrderRangeHttpTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: order_range_http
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
                  - name: order_count
                    expression: {sql: COUNT(order_id)}
                    datatype: Integer
            """;

    private static CairnApplication.Running server;
    private static HttpClient http;

    @BeforeAll
    static void start() throws Exception {
        var h2 = new org.h2.jdbcx.JdbcDataSource();
        h2.setURL("jdbc:h2:mem:orderrange" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;MODE=MySQL");
        h2.setUser("sa");
        var model = OssieLoader.load(new ByteArrayInputStream(
                MODEL.getBytes(StandardCharsets.UTF_8)), "<order-range-http>");
        server = CairnApplication.start(
                CairnApplication.Config.ofModel(model, 0, Policies.open()).dataSource(h2));
        http = HttpClient.newHttpClient();
    }

    @AfterAll
    static void stop() {
        if (server != null) {
            server.stop();
        }
    }

    private static HttpResponse<String> post(String path, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.port() + path))
                .header("Content-Type", "application/json")
                .header("X-Cairn-User", "u1")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("orderBy 对象数组与字符串简写都进 SQL，plan 回显排序")
    void orderByCompiledAndEchoed() throws Exception {
        var r = post("/compile", """
                {"metrics":["revenue"],"groupBy":["orders.region"],
                 "orderBy":[{"field":"revenue","direction":"desc"},{"field":"orders.region"}],
                 "limit":5}
                """);
        assertThat(r.statusCode()).isEqualTo(200);
        JsonNode body = JSON.readTree(r.body());
        assertThat(body.get("sql").asText()).contains("ORDER BY").contains("DESC").contains("LIMIT");
        JsonNode ob = body.get("plan").get("orderBy");
        assertThat(ob.size()).isEqualTo(2);
        assertThat(ob.get(0).get("field").asText()).isEqualTo("revenue");
        assertThat(ob.get(0).get("direction").asText()).isEqualTo("DESC");
        assertThat(ob.get(1).get("field").asText()).isEqualTo("orders.region");
        assertThat(ob.get(1).get("direction").asText()).isEqualTo("ASC");

        var shortForm = post("/compile", """
                {"metrics":["revenue"],"groupBy":["orders.region"],"orderBy":["revenue desc"]}
                """);
        assertThat(shortForm.statusCode()).isEqualTo(200);
        JsonNode sb = JSON.readTree(shortForm.body());
        assertThat(sb.get("sql").asText()).contains("DESC");
        assertThat(sb.get("plan").get("orderBy").get(0).get("field").asText()).isEqualTo("revenue");
    }

    @Test
    @DisplayName("timeRange {field, from, to} 进 WHERE，plan 回显半开区间")
    void timeRangeCompiledAndEchoed() throws Exception {
        var r = post("/compile", """
                {"metrics":["revenue"],"groupBy":["orders.region"],
                 "timeRange":{"field":"orders.order_date","from":"2026-01-01","to":"2026-02-01"}}
                """);
        assertThat(r.statusCode()).isEqualTo(200);
        JsonNode body = JSON.readTree(r.body());
        assertThat(body.get("sql").asText()).contains(">=").contains("<");
        assertThat(body.get("params").toString()).contains("2026-01-01").contains("2026-02-01");
        JsonNode tr = body.get("plan").get("timeRange");
        assertThat(tr.get("field").asText()).isEqualTo("orders.order_date");
        assertThat(tr.get("from").asText()).isEqualTo("2026-01-01");
        assertThat(tr.get("to").asText()).isEqualTo("2026-02-01");
    }

    @Test
    @DisplayName("orderBy 结构/方向不合法 → 400")
    void malformedOrderByIs400() throws Exception {
        assertThat(post("/compile", """
                {"metrics":["revenue"],"orderBy":{"field":"revenue"}}
                """).statusCode()).isEqualTo(400);
        assertThat(post("/compile", """
                {"metrics":["revenue"],"orderBy":[{"field":"revenue","bogus":1}]}
                """).statusCode()).isEqualTo(400);
        assertThat(post("/compile", """
                {"metrics":["revenue"],"orderBy":["revenue sideways"]}
                """).statusCode()).isEqualTo(400);
        assertThat(post("/compile", """
                {"metrics":["revenue"],"orderBy":[123]}
                """).statusCode()).isEqualTo(400);
    }

    @Test
    @DisplayName("timeRange 非法键/结构 → 400")
    void malformedTimeRangeIs400() throws Exception {
        assertThat(post("/compile", """
                {"metrics":["revenue"],"timeRange":["orders.order_date"]}
                """).statusCode()).isEqualTo(400);
        assertThat(post("/compile", """
                {"metrics":["revenue"],"timeRange":{"field":"orders.order_date","until":"2026-01-01"}}
                """).statusCode()).isEqualTo(400);
    }

    @Test
    @DisplayName("orderBy 不在查询的指标/分组里 → 422 INVALID_ORDER_BY")
    void orderByUnknownFieldIs422() throws Exception {
        var r = post("/compile", """
                {"metrics":["revenue"],"groupBy":["orders.region"],
                 "orderBy":[{"field":"amount","direction":"desc"}]}
                """);
        assertThat(r.statusCode()).isEqualTo(422);
        assertThat(JSON.readTree(r.body()).get("reason").asText()).isEqualTo("INVALID_ORDER_BY");
    }

    @Test
    @DisplayName("timeRange 字段不是时间字段 → 422 INVALID_TIME_RANGE")
    void invalidTimeRangeIs422() throws Exception {
        var notTime = post("/compile", """
                {"metrics":["revenue"],"timeRange":{"field":"orders.region","from":"2026-01-01"}}
                """);
        assertThat(notTime.statusCode()).isEqualTo(422);
        assertThat(JSON.readTree(notTime.body()).get("reason").asText())
                .isEqualTo("INVALID_TIME_RANGE");

        var missing = post("/compile", """
                {"metrics":["revenue"],
                 "timeRange":{"field":"orders.order_date","from":"2026-01-01T25:00:00"}}
                """);
        assertThat(missing.statusCode()).isEqualTo(400);
    }

    @Test
    @DisplayName("timeRange from >= to 或两界全缺 → 400（构造时即拒绝，不进编译）")
    void reversedOrEmptyTimeRangeIs400() throws Exception {
        var reversed = post("/compile", """
                {"metrics":["revenue"],
                 "timeRange":{"field":"orders.order_date","from":"2026-02-01","to":"2026-01-01"}}
                """);
        assertThat(reversed.statusCode()).isEqualTo(400);

        var neither = post("/compile", """
                {"metrics":["revenue"],"timeRange":{"field":"orders.order_date"}}
                """);
        assertThat(neither.statusCode()).isEqualTo(400);
    }
}
