package com.liusongbo.cairn.mcp;

import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.ir.ConceptClosure;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import com.liusongbo.cairn.spec.tool.Toolbox;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link CairnTools} 的行为 —— MCP 层的工具逻辑。
 *
 * <h2>测什么</h2>
 *
 * <p>不测「JSON 长什么样」（那是协议层的事），只测**语义正确性**：
 * 哪些维度被判定为安全、拒绝时是否带可重试的替代方案、
 * 未知参数是否报错而不是静默忽略。
 *
 * <p>模型用测试夹具里那份「一个事实 + 一个会放大的维度」，
 * 这样能真正验到 {@code get_dimensions} 的安全过滤。
 */
@DisplayName("MCP 工具实现")
class CairnToolsTest {

    /** 一个会放大行数的维度：orders 一对多 order_items。 */
    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: mcp_fixture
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
                  - name: customer_id
                    expression: {sql: customer_id}
                  - name: order_date
                    expression: {sql: order_date}
                    datatype: Date
                    dimension: {is_time: true}
                metrics:
                  - name: revenue
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
              - name: order_items
                source: fact_items
                primary_key: [item_id]
                fields:
                  - name: item_id
                    expression: {sql: item_id}
                  - name: order_id
                    expression: {sql: order_id}
                  - name: qty
                    expression: {sql: qty}
                    datatype: Integer
                metrics:
                  - name: item_qty
                    expression: {sql: SUM(qty)}
                    datatype: Integer
              - name: customers
                source: dim_customers
                primary_key: [customer_id]
                fields:
                  - name: customer_id
                    expression: {sql: customer_id}
                  - name: name
                    expression: {sql: name}
                    datatype: String
            relationships:
              - name: items_to_orders
                from: order_items
                to: orders
                from_columns: [order_id]
                to_columns: [order_id]
                cardinality: MANY_TO_ONE
              - name: orders_to_customers
                from: orders
                to: customers
                from_columns: [customer_id]
                to_columns: [customer_id]
                cardinality: MANY_TO_ONE
            """;

    private CairnTools tools;
    private final Principal who = Principal.anonymous();

    @BeforeEach
    void setUp() throws Exception {
        var model = OssieLoader.load(
                new ByteArrayInputStream(MODEL.getBytes(StandardCharsets.UTF_8)),
                "<mcp-test>");
        tools = new CairnTools(model, Policies.open(), SqlDialect.MYSQL,
                ConceptClosure.none(), null);
    }

    @Nested
    @DisplayName("list_metrics")
    class ListMetrics {

        @Test
        @DisplayName("列出全部指标，带所属数据集")
        void listsAll() {
            var metrics = tools.listMetrics(who);

            assertThat(metrics).extracting(m -> m.get("name"))
                    .containsExactlyInAnyOrder("revenue", "item_qty");
            assertThat(metrics).allSatisfy(m -> assertThat(m.get("forbidden"))
                    .isEqualTo(false));
        }

        @Test
        @DisplayName("全拒策略下标记 forbidden，但仍然列出 —— 「没权限」不等于「不存在」")
        void marksForbidden() {
            var denied = new CairnTools(tools.model(), Policies.denyAll(),
                    SqlDialect.MYSQL, ConceptClosure.none(), null);

            var metrics = denied.listMetrics(who);

            assertThat(metrics).isNotEmpty();
            assertThat(metrics).allSatisfy(m -> assertThat(m.get("forbidden"))
                    .isEqualTo(true));
        }
    }

    @Nested
    @DisplayName("get_dimensions —— 不安全的维度必须被挡住")
    class GetDimensions {

        @Test
        @DisplayName("revenue 能按 region 与 customers.name 分组")
        void safeDimensions() {
            var dims = tools.getDimensions("revenue", who);

            assertThat(dims).contains("orders.region", "customers.name");
        }

        @Test
        @DisplayName("revenue 不能按 order_items.qty 分组 —— 那是 fan-out")
        void blocksFanOut() {
            // orders 一对多 order_items。按明细字段分组时，revenue 会被按
            // 明细行数复制。这个组合必须从安全列表里消失。
            var dims = tools.getDimensions("revenue", who);

            assertThat(dims).doesNotContain("order_items.qty");
        }

        @Test
        @DisplayName("item_qty 反而可以按 order_items 自己的字段分组")
        void measureOwnTableIsSafe() {
            var dims = tools.getDimensions("item_qty", who);

            assertThat(dims).contains("order_items.qty");
        }

        @Test
        @DisplayName("未知指标报错，不返回空列表（空列表会被当成「一个维度都没有」）")
        void unknownMetric() {
            assertThat(org.assertj.core.api.Assertions.catchThrowable(
                            () -> tools.getDimensions("nope", who)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("nope");
        }
    }

    @Nested
    @DisplayName("describe_metric")
    class DescribeMetric {

        @Test
        @DisplayName("同时给出安全与不安全的维度，且不安全的带原因")
        void includesUnsafeWithReason() {
            var d = tools.describeMetric("revenue", who);

            @SuppressWarnings("unchecked")
            var safe = (List<Map<String, Object>>) d.get("safeDimensions");
            @SuppressWarnings("unchecked")
            var unsafe = (List<Map<String, Object>>) d.get("unsafeDimensions");

            assertThat(safe).extracting(m -> m.get("name")).contains("orders.region");
            assertThat(unsafe).extracting(m -> m.get("name")).contains("order_items.qty");
            assertThat(unsafe).allSatisfy(m -> {
                assertThat(m.get("reason")).isIn("UNSAFE_FANOUT", "MISSING_CARDINALITY");
                assertThat((String) m.get("why")).isNotBlank();
            });
        }
    }

    @Nested
    @DisplayName("query_metrics")
    class QueryMetrics {

        @Test
        @DisplayName("安全组合：编译成功，未配数据源时明说只编译")
        void safeQuery() {
            var r = tools.queryMetrics(List.of("revenue"), List.of("orders.region"),
                    List.of(), null, null, who);

            assertThat(r.get("status")).isEqualTo("compiled");
            assertThat(r.get("executed")).isEqualTo(false);
            assertThat((String) r.get("note")).contains("未配置数据源");
            assertThat((String) r.get("sql")).contains("SELECT");
        }

        @Test
        @DisplayName("编译成功的响应里带证据包 —— agent 能解释「为什么这个数字可信」")
        void carriesEvidence() {
            var r = tools.queryMetrics(List.of("revenue"), List.of("orders.region"),
                    List.of(), null, null, who);

            @SuppressWarnings("unchecked")
            var ev = (java.util.Map<String, Object>) r.get("evidence");
            assertThat(ev).as("编译成功却不给证据，等于不给解释").isNotNull();
            @SuppressWarnings("unchecked")
            var checks = (java.util.List<java.util.Map<String, Object>>) ev.get("checks");
            assertThat(checks).isNotEmpty();
            // 每条判定都要带依据，不能只有名字和结论
            assertThat(checks).allSatisfy(c -> {
                assertThat(c.get("name")).isNotNull();
                assertThat((String) c.get("detail")).isNotBlank();
            });
            @SuppressWarnings("unchecked")
            var path = (java.util.Map<String, Object>) ev.get("path");
            assertThat((java.util.List<String>) path.get("metrics")).contains("revenue");
            // 行级权限必须出现 —— 用户以为看的是全量，那是最容易误解的一处
            assertThat((java.util.List<?>) ev.get("rowScopes")).isNotNull();
        }

        @Test
        @DisplayName("fan-out 组合被拒绝，带可行动的建议")
        void rejectedQuery() {
            var r = tools.queryMetrics(List.of("revenue"),
                    List.of("order_items.qty"), List.of(), null, null, who);

            assertThat(r.get("status")).isEqualTo("rejected");
            assertThat(r.get("reason")).isEqualTo("UNSAFE_FANOUT");
            assertThat((String) r.get("suggestion")).isNotBlank();
        }

        @Test
        @DisplayName("未知操作符报错 —— 不静默丢掉条件")
        void unknownOperator() {
            var r = tools.queryMetrics(List.of("revenue"), List.of(),
                    List.of(Map.of("field", "orders.region",
                            "operator", "LIKE", "value", "华东%")),
                    null, null, who);

            assertThat(r.get("status")).isEqualTo("error");
            assertThat(r.get("code")).isEqualTo("bad_request");
            assertThat((String) r.get("message")).contains("LIKE");
        }

        @Test
        @DisplayName("筛选值允许为数字/布尔，按类型绑定")
        void typedFilterValues() {
            var r = tools.queryMetrics(List.of("revenue"), List.of(),
                    List.of(Map.of("field", "orders.region",
                            "operator", "EQ", "value", 123)),
                    null, null, who);

            // 数字被当作值编译；这里只断言没有因为类型而报错
            assertThat(r.get("status")).isIn("compiled", "rejected");
        }

        @Test
        @DisplayName("IS_NULL 不需要值，也不能带值")
        void isNullFilter() {
            var ok = tools.queryMetrics(List.of("revenue"), List.of(),
                    List.of(Map.of("field", "orders.region", "operator", "IS_NULL")),
                    null, null, who);
            assertThat(ok.get("status")).isIn("compiled", "rejected");

            var bad = tools.queryMetrics(List.of("revenue"), List.of(),
                    List.of(Map.of("field", "orders.region", "operator", "IS_NULL",
                            "value", "x")),
                    null, null, who);
            assertThat(bad.get("status")).isEqualTo("error");
        }
    }

    @Nested
    @DisplayName("rejection_stats")
    class RejectionStats {

        @Test
        @DisplayName("注入统计来源时返回原因、次数、fixableBy 与受影响关系")
        void returnsAggregatedStats() {
            var view = com.liusongbo.cairn.web.audit.RejectionStatsView.build(7,
                    List.of(new com.liusongbo.cairn.web.audit.AuditQuery.RejectionRow(
                                    "MISSING_CARDINALITY", List.of("revenue")),
                            new com.liusongbo.cairn.web.audit.AuditQuery.RejectionRow(
                                    "MISSING_CARDINALITY", List.of("revenue")),
                            new com.liusongbo.cairn.web.audit.AuditQuery.RejectionRow(
                                    "FORBIDDEN", List.of("revenue"))),
                    List.of(new com.liusongbo.cairn.spec.ossie.ModelLint.Finding(
                            com.liusongbo.cairn.spec.ossie.ModelLint.Code.MISSING_CARDINALITY,
                            com.liusongbo.cairn.spec.ossie.ModelLint.Severity.BLOCKING,
                            "items_to_orders", "缺基数", "补上")));
            var withStats = new CairnTools(tools.model(), Policies.open(), SqlDialect.MYSQL,
                    ConceptClosure.none(), null, days -> view);

            var out = withStats.rejectionStats(7);

            assertThat(out.get("available")).isEqualTo(true);
            assertThat(out.get("totalRejections")).isEqualTo(3);
            @SuppressWarnings("unchecked")
            var byReason = (List<Map<String, Object>>) out.get("byReason");
            assertThat(byReason).hasSize(2);
            assertThat(byReason.get(0).get("reason")).isEqualTo("MISSING_CARDINALITY");
            assertThat(byReason.get(0).get("fixableBy")).isEqualTo("MODEL_AUTHOR");
            assertThat(byReason.get(0).get("hint").toString()).contains("2 次");
            assertThat(byReason.get(0).get("affectedRelationships")).isEqualTo(List.of("items_to_orders"));
        }

        @Test
        @DisplayName("没有统计来源时明确说 available=false，不返回空列表误导")
        void noSource() {
            var out = tools.rejectionStats(7);
            assertThat(out.get("available")).isEqualTo(false);
            assertThat(out.get("reason").toString()).contains("审计");
        }
    }

    /** 把 Map 里的列表取成 List<String>，避免通配符推断问题。 */
    @SuppressWarnings("unchecked")
    private static java.util.List<String> strList(Object o) {
        return o == null ? java.util.List.of() : (java.util.List<String>) o;
    }

    @Nested
    @DisplayName("血缘：lineage / field_impact")
    class Lineage {

        @Test
        @DisplayName("lineage：指标读了哪些表与列")
        void lineageOfMetric() {
            // 注意夹具里 revenue 的表达式是 SUM(amount)，但 orders 表**没有**
            // amount 字段 —— 血缘会如实报告「读了 orders，但一列都没对上」。
            //
            // 这不是缺陷，是血缘应有的诚实：它说的是「从表达式能认出的列」，
            // 认不出就为空，不会编一个。
            var r = tools.lineage("revenue");

            assertThat(r.get("metric")).isEqualTo("revenue");
            assertThat(strList(r.get("datasets"))).containsExactly("orders");
            assertThat(strList(r.get("physicalTables"))).containsExactly("fact_orders");
        }

        @Test
        @DisplayName("lineage：表达式里的列都认得出时，逐列报出")
        void lineageReportsFields() {
            // item_qty 的表达式是 SUM(qty)，order_items 确实有 qty 字段
            var r = tools.lineage("item_qty");

            assertThat(strList(r.get("datasets"))).containsExactly("order_items");
            assertThat(strList(r.get("fields"))).containsExactly("order_items.qty");
        }

        @Test
        @DisplayName("lineage：未知指标报 unknown_metric，并列出可用的")
        void lineageUnknown() {
            @SuppressWarnings("unchecked")
            var r = tools.lineage("ghost");

            assertThat(r.get("status")).isEqualTo("error");
            assertThat(r.get("code")).isEqualTo("unknown_metric");
            assertThat((String) r.get("message")).contains("revenue");
        }

        @Test
        @DisplayName("field_impact：改字段影响哪些指标")
        void impactOfField() {
            // order_items.qty 被 item_qty 用着
            var r = tools.fieldImpact("order_items.qty");

            assertThat(strList(r.get("metrics"))).contains("item_qty");
            assertThat(r.get("note")).isNull();
        }

        @Test
        @DisplayName("field_impact：只用于 join 的字段要说清「影响关系不影响指标值」")
        void impactOfJoinOnlyField() {
            var r = tools.fieldImpact("order_items.order_id");

            // order_id 不出现在任何指标表达式里，但它是 items_to_orders 的连接列
            assertThat(strList(r.get("metrics"))).isEmpty();
            assertThat(strList(r.get("relationships"))).contains("items_to_orders");
            assertThat((String) r.get("note"))
                    .contains("不在任何指标表达式里")
                    .contains("join 条件");
        }

        @Test
        @DisplayName("field_impact：未知字段报 unknown_field")
        void impactUnknownField() {
            var r = tools.fieldImpact("orders.ghost");

            assertThat(r.get("status")).isEqualTo("error");
            assertThat(r.get("code")).isEqualTo("unknown_field");
        }

        @Test
        @DisplayName("field_impact：真没用到时说「改了不影响查询」")
        void impactUnusedField() {
            // customers.name 既不在指标表达式里，也不是连接列
            var r = tools.fieldImpact("customers.name");

            assertThat(strList(r.get("metrics"))).isEmpty();
            assertThat(strList(r.get("relationships"))).isEmpty();
            assertThat((String) r.get("note")).contains("不会影响查询结果");
        }
    }

    @Nested
    @DisplayName("explain_rejection")
    class Explain {

        @Test
        @DisplayName("对能编译的查询，明说「没有被拒绝」，而不是给一个空解释")
        void notRejected() {
            var r = tools.explainRejection(List.of("revenue"), List.of("orders.region"),
                    List.of(), null, who);

            assertThat(r.get("status")).isEqualTo("ok");
            assertThat((String) r.get("note")).contains("没有被拒绝");
        }

        @Test
        @DisplayName("对拒绝的查询，给出原因/建议/可重试的替代方案")
        void explains() {
            var r = tools.explainRejection(List.of("revenue"),
                    List.of("order_items.qty"), List.of(), null, who);

            assertThat(r.get("status")).isEqualTo("rejected");
            assertThat(r.get("reason")).isEqualTo("UNSAFE_FANOUT");
            assertThat(r.get("recoverable")).isEqualTo(true);
            assertThat((String) r.get("explain")).isNotBlank();
            assertThat((String) r.get("suggestion")).isNotBlank();
            assertThat(r.get("alternatives")).isInstanceOf(List.class);
        }
    }

    @Nested
    @DisplayName("Toolbox 的边界：安全维度判定与真编译一致")
    class ToolboxConsistency {

        @Test
        @DisplayName("get_dimensions 里的每个维度，拿去编译都必须通过")
        void everySafeDimensionCompiles() {
            var model = tools.model();
            for (String dim : Toolbox.safeDimensionNames(model, "revenue",
                    Policies.open(), who, ConceptClosure.none(), SqlDialect.MYSQL)) {
                var r = com.liusongbo.cairn.spec.Cairn.compile(model,
                        new com.liusongbo.cairn.spec.ir.MetricQuery(List.of("revenue"),
                                List.of(dim), List.of(),
                                com.liusongbo.cairn.spec.ir.TimeGrain.DAY, null),
                        SqlDialect.MYSQL, Policies.open(), who, ConceptClosure.none());
                assertThat(r).as("get_dimensions 返回了 %s，但它编译不过", dim)
                        .isInstanceOf(com.liusongbo.cairn.spec.plan.CompileResult.Compiled.class);
            }
        }
    }

    @Nested
    @DisplayName("筛选解析 —— 层级筛选用 / 误用")
    class Filters {

        @Test
        @DisplayName("IN_SUBTREE 缺 hierarchyConcept 时拒绝，而不是猜一个概念")
        void hierarchyNeedsConcept() {
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    CairnTools.parseFilters(List.of(Map.of(
                            "field", "orders.region",
                            "operator", "IN_SUBTREE",
                            "value", "east"))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("hierarchyConcept");
        }

        @Test
        @DisplayName("带 hierarchyConcept 时解析成层级值")
        void hierarchyParses() {
            var fs = CairnTools.parseFilters(List.of(Map.of(
                    "field", "orders.region",
                    "operator", "IN_SUBTREE",
                    "value", "east",
                    "hierarchyConcept", "Region")));
            assertThat(fs).hasSize(1);
            assertThat(fs.get(0).value()).isInstanceOf(
                    com.liusongbo.cairn.spec.ir.Filter.Value.Hierarchy.class);
            var h = (com.liusongbo.cairn.spec.ir.Filter.Value.Hierarchy) fs.get(0).value();
            assertThat(h.concept()).isEqualTo("Region");
            assertThat(h.seed()).isEqualTo(
                    com.liusongbo.cairn.spec.ir.Filter.Value.text("east"));
        }

        @Test
        @DisplayName("层级起点是列表时拒绝 —— 一棵子树不能有多个根")
        void hierarchySeedMustBeScalar() {
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    CairnTools.parseFilters(List.of(Map.of(
                            "field", "orders.region",
                            "operator", "IN_ANCESTORS",
                            "value", List.of("a", "b"),
                            "hierarchyConcept", "Region"))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("一个具体值");
        }

        @Test
        @DisplayName("普通操作符上带 hierarchyConcept 是错误 —— 不静默忽略")
        void conceptOnPlainOperatorIsRejected() {
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    CairnTools.parseFilters(List.of(Map.of(
                            "field", "orders.region",
                            "operator", "EQ",
                            "value", "east",
                            "hierarchyConcept", "Region"))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("IN_SUBTREE");
        }
    }

    @Nested
    @DisplayName("orderBy 与 timeRange")
    class OrderRange {

        @Test
        @DisplayName("orderBy + timeRange 进 SQL，plan 回显")
        void compiledWithOrderAndRange() {
            var r = tools.queryMetrics(List.of("revenue"), List.of("orders.region"),
                    List.of(), null,
                    Map.of("field", "orders.order_date", "from", "2026-01-01", "to", "2026-02-01"),
                    List.of(Map.of("field", "revenue", "direction", "desc")),
                    null, who);

            assertThat(r.get("status")).isEqualTo("compiled");
            String sql = (String) r.get("sql");
            assertThat(sql).contains("ORDER BY").contains("DESC");
            @SuppressWarnings("unchecked")
            var plan = (java.util.Map<String, Object>) r.get("plan");
            @SuppressWarnings("unchecked")
            var ob = (java.util.List<java.util.Map<String, Object>>) plan.get("orderBy");
            assertThat(ob).hasSize(1);
            assertThat(ob.get(0).get("field")).isEqualTo("revenue");
            assertThat(ob.get(0).get("direction")).isEqualTo("DESC");
            @SuppressWarnings("unchecked")
            var tr = (java.util.Map<String, Object>) plan.get("timeRange");
            assertThat(tr.get("field")).isEqualTo("orders.order_date");
            assertThat(tr.get("from")).isEqualTo("2026-01-01");
            assertThat(tr.get("to")).isEqualTo("2026-02-01");
        }

        @Test
        @DisplayName("排序字段不在本次查询的指标/分组里 → 拒绝 INVALID_ORDER_BY")
        void orderByUnknownFieldRejected() {
            var r = tools.queryMetrics(List.of("revenue"), List.of("orders.region"),
                    List.of(), null, null,
                    List.of(Map.of("field", "orders.region_x", "direction", "asc")),
                    null, who);
            assertThat(r.get("status")).isEqualTo("rejected");
            assertThat(r.get("reason")).isEqualTo("INVALID_ORDER_BY");
        }

        @Test
        @DisplayName("timeRange 字段不是时间字段 → 拒绝 INVALID_TIME_RANGE")
        void timeRangeOnNonTimeFieldRejected() {
            var r = tools.queryMetrics(List.of("revenue"), List.of(), List.of(), null,
                    Map.of("field", "orders.region", "from", "2026-01-01"), null, null, who);
            assertThat(r.get("status")).isEqualTo("rejected");
            assertThat(r.get("reason")).isEqualTo("INVALID_TIME_RANGE");
        }

        @Test
        @DisplayName("timeRange 不认识的键 → bad_request，不静默忽略")
        void timeRangeUnknownKeyIsError() {
            var r = tools.queryMetrics(List.of("revenue"), List.of(), List.of(), null,
                    Map.of("field", "orders.order_date", "until", "2026-01-01"), null, null, who);
            assertThat(r.get("status")).isEqualTo("error");
            assertThat(r.get("code")).isEqualTo("bad_request");
            assertThat((String) r.get("message")).contains("until");
        }

        @Test
        @DisplayName("timeRange 两界全缺或 from >= to → bad_request")
        void timeRangeInvalidBounds() {
            var neither = tools.queryMetrics(List.of("revenue"), List.of(), List.of(), null,
                    Map.of("field", "orders.order_date"), null, null, who);
            assertThat(neither.get("status")).isEqualTo("error");

            var reversed = tools.queryMetrics(List.of("revenue"), List.of(), List.of(), null,
                    Map.of("field", "orders.order_date", "from", "2026-02-01", "to", "2026-01-01"),
                    null, null, who);
            assertThat(reversed.get("status")).isEqualTo("error");
        }

        @Test
        @DisplayName("orderBy 项缺 field / 方向不合法 / 未知键 → bad_request")
        void orderByMalformedIsError() {
            var noField = tools.queryMetrics(List.of("revenue"), List.of(), List.of(), null,
                    null, List.of(Map.of("direction", "desc")), null, who);
            assertThat(noField.get("status")).isEqualTo("error");

            var badDir = tools.queryMetrics(List.of("revenue"), List.of(), List.of(), null,
                    null, List.of(Map.of("field", "revenue", "direction", "sideways")), null, who);
            assertThat(badDir.get("status")).isEqualTo("error");

            var unknownKey = tools.queryMetrics(List.of("revenue"), List.of(), List.of(), null,
                    null, List.of(Map.of("field", "revenue", "bogus", "x")), null, who);
            assertThat(unknownKey.get("status")).isEqualTo("error");
        }

        @Test
        @DisplayName("方向接受中文/英文别名；字符串简写在 MCP 里只认对象（HTTP 才支持简写）")
        void directionAliases() {
            var r = tools.queryMetrics(List.of("revenue"), List.of("orders.region"),
                    List.of(), null, null,
                    List.of(Map.of("field", "revenue", "direction", "降序")), null, who);
            assertThat(r.get("status")).isEqualTo("compiled");
            assertThat((String) r.get("sql")).contains("DESC");
        }
    }
}
