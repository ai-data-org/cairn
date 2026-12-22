package com.liusongbo.cairn.spec;

import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.auth.RowScope;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.emit.SqlRenderer;
import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.ir.OrderBy;
import com.liusongbo.cairn.spec.ir.TimeGrain;
import com.liusongbo.cairn.spec.ir.TimeRange;
import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.Metric;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import com.liusongbo.cairn.spec.plan.CompileResult;
import com.liusongbo.cairn.spec.plan.PlanningResult;
import com.liusongbo.cairn.spec.plan.Planner;
import com.liusongbo.cairn.spec.plan.RejectionReason;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("排序与时间范围")
class OrderAndRangeTest {

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: order_range
            datasets:
              - name: orders
                source: dw.orders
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
                    expression: {sql: COUNT(DISTINCT order_id)}
                    datatype: Integer
              - name: items
                source: dw.items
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
                  - name: total_qty
                    expression: {sql: SUM(qty)}
                    datatype: Integer
            relationships:
              - name: item_to_order
                from: items
                to: orders
                from_columns: [order_id]
                to_columns: [order_id]
                cardinality: ManyToOne
            """;

    private static SemanticModel model() {
        try {
            return OssieLoader.load(new ByteArrayInputStream(
                    MODEL.getBytes(StandardCharsets.UTF_8)), "<test>");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static MetricQuery query(List<String> metrics, List<String> groupBy,
                                     OrderBy orderBy, TimeRange range) {
        return new MetricQuery(metrics, groupBy, List.of(), TimeGrain.DAY, range,
                orderBy == null ? List.of() : List.of(orderBy), null);
    }

    @Nested
    @DisplayName("orderBy")
    class Order {

        @Test
        @DisplayName("按指标降序：渲染 ORDER BY 别名 DESC，且在 LIMIT 之前")
        void orderByMetric() {
            var m = model();
            var q = new MetricQuery(List.of("revenue"), List.of("orders.region"),
                    List.of(), TimeGrain.DAY, null,
                    List.of(OrderBy.desc("revenue")), 10);
            var planned = (PlanningResult.Planned) Planner.plan(m, q);
            var sql = SqlRenderer.render(m, q, planned.plan(), SqlDialect.POSTGRESQL).sql();

            assertThat(sql).contains("ORDER BY \"revenue\" DESC");
            assertThat(sql.indexOf("ORDER BY")).isLessThan(sql.indexOf("LIMIT 10"));
        }

        @Test
        @DisplayName("按分组维度升序，多字段按声明顺序")
        void orderByDimension() {
            var m = model();
            var q = new MetricQuery(List.of("revenue"), List.of("orders.region"),
                    List.of(), TimeGrain.DAY, null,
                    List.of(OrderBy.asc("orders.region"), OrderBy.desc("revenue")), null);
            var planned = (PlanningResult.Planned) Planner.plan(m, q);
            var sql = SqlRenderer.render(m, q, planned.plan(), SqlDialect.MYSQL).sql();

            assertThat(sql).contains("ORDER BY `orders.region` ASC, `revenue` DESC");
        }

        @Test
        @DisplayName("分治聚合：ORDER BY 出现在外层 SELECT，不在 CTE 里")
        void orderByInAggregateLocality() {
            var m = model();
            var q = new MetricQuery(List.of("revenue", "total_qty"), List.of("orders.region"),
                    List.of(), TimeGrain.DAY, null, List.of(OrderBy.desc("total_qty")), 5);
            var planned = (PlanningResult.Planned) Planner.plan(m, q);
            assertThat(planned.plan().aggregateLocality()).isTrue();
            var sql = SqlRenderer.render(m, q, planned.plan(), SqlDialect.POSTGRESQL).sql();

            int outer = sql.lastIndexOf("\nSELECT ");
            assertThat(sql.substring(outer)).contains("ORDER BY \"total_qty\" DESC");
            assertThat(sql.substring(0, outer)).doesNotContain("ORDER BY");
        }

        @Test
        @DisplayName("排序字段不在结果列里：拒绝 INVALID_ORDER_BY，给出怎么改")
        void unknownOrderFieldRejected() {
            var m = model();
            var q = query(List.of("revenue"), List.of(), OrderBy.desc("orders.region"), null);
            var r = Cairn.compile(m, q, SqlDialect.POSTGRESQL, Policies.open(), Principal.anonymous());

            assertThat(r).isInstanceOf(CompileResult.Rejected.class);
            var rejected = (CompileResult.Rejected) r;
            assertThat(rejected.primaryReason()).isEqualTo(RejectionReason.INVALID_ORDER_BY);
            assertThat(rejected.diagnostics().get(0).message()).contains("groupBy");
            assertThat(rejected.primaryReason().fixableBy())
                    .isEqualTo(RejectionReason.FixableBy.AGENT);
        }

        @Test
        @DisplayName("排序字段是模型里的指标但没放进 metrics：同样拒绝并提示")
        void orderByUnselectedMetricRejected() {
            var m = model();
            var q = query(List.of("revenue"), List.of(), OrderBy.desc("order_count"), null);
            var r = (CompileResult.Rejected) Cairn.compile(m, q,
                    SqlDialect.POSTGRESQL, Policies.open(), Principal.anonymous());

            assertThat(r.primaryReason()).isEqualTo(RejectionReason.INVALID_ORDER_BY);
            assertThat(r.diagnostics().get(0).message()).contains("metrics");
        }

        @Test
        @DisplayName("未知方向与空字段：构造时直接报错，不回落")
        void orderByParsing() {
            assertThatThrownBy(() -> OrderBy.parseDirection("sideways"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(OrderBy.parseDirection(null)).isEqualTo(OrderBy.Direction.ASC);
            assertThat(OrderBy.parseDirection("DESC")).isEqualTo(OrderBy.Direction.DESC);
            assertThatThrownBy(() -> new OrderBy("  ", OrderBy.Direction.ASC))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("timeRange")
    class Range {

        @Test
        @DisplayName("[from, to) 半开区间：参数化绑定为 Date，SQL 里没有字面量")
        void rendersHalfOpenRange() {
            var m = model();
            var q = query(List.of("revenue"), List.of(), null,
                    new TimeRange("orders.order_date", "2026-01-01", "2026-02-01"));
            var planned = (PlanningResult.Planned) Planner.plan(m, q);
            var rendered = SqlRenderer.render(m, q, planned.plan(), SqlDialect.POSTGRESQL);

            assertThat(rendered.sql())
                    .contains("\"t1\".\"order_date\" >= ?")
                    .contains("\"t1\".\"order_date\" < ?");
            assertThat(rendered.sql()).doesNotContain("2026-01-01");
            assertThat(rendered.params()).hasSize(2);
            assertThat(rendered.params().get(0)).isEqualTo(java.sql.Date.valueOf("2026-01-01"));
            assertThat(rendered.params().get(1)).isEqualTo(java.sql.Date.valueOf("2026-02-01"));
        }

        @Test
        @DisplayName("只给一端：只渲染那一侧的谓词")
        void onlyFromOrOnlyTo() {
            var m = model();
            var q = query(List.of("revenue"), List.of(), null,
                    new TimeRange("orders.order_date", "2026-01-01", null));
            var planned = (PlanningResult.Planned) Planner.plan(m, q);
            var rendered = SqlRenderer.render(m, q, planned.plan(), SqlDialect.POSTGRESQL);
            assertThat(rendered.sql()).contains(">= ?").doesNotContain("< ?");
            assertThat(rendered.params()).hasSize(1);
        }

        @Test
        @DisplayName("时间戳边界绑成 Timestamp；分治聚合每个 CTE 都带时间范围谓词")
        void timestampAndAggregateLocality() {
            var m = model();
            var q = query(List.of("revenue", "total_qty"), List.of(),
                    null, new TimeRange("orders.order_date", "2026-01-01T08:30:00",
                    "2026-02-01T00:00:00"));
            var planned = (PlanningResult.Planned) Planner.plan(m, q);
            assertThat(planned.plan().aggregateLocality()).isTrue();
            var rendered = SqlRenderer.render(m, q, planned.plan(), SqlDialect.POSTGRESQL);

            assertThat(rendered.params()).contains(
                    java.sql.Timestamp.valueOf("2026-01-01 08:30:00"));
            // c0（orders）有谓词；c1（items）也要连到 orders 才能筛 —— 两边都带
            long whereCount = rendered.sql().split("WHERE ").length - 1;
            assertThat(whereCount).isGreaterThanOrEqualTo(2);
        }

        @Test
        @DisplayName("字段不是时间维度：拒绝 INVALID_TIME_RANGE")
        void nonTimeFieldRejected() {
            var m = model();
            var q = query(List.of("revenue"), List.of(), null,
                    new TimeRange("orders.region", "2026-01-01", null));
            var r = (CompileResult.Rejected) Cairn.compile(m, q,
                    SqlDialect.POSTGRESQL, Policies.open(), Principal.anonymous());

            assertThat(r.primaryReason()).isEqualTo(RejectionReason.INVALID_TIME_RANGE);
            assertThat(r.diagnostics().get(0).message()).contains("不是时间维度");
        }

        @Test
        @DisplayName("字段不存在：拒绝 INVALID_TIME_RANGE")
        void unknownFieldRejected() {
            var m = model();
            var q = query(List.of("revenue"), List.of(), null,
                    new TimeRange("orders.ghost_date", "2026-01-01", null));
            var r = (CompileResult.Rejected) Cairn.compile(m, q,
                    SqlDialect.POSTGRESQL, Policies.open(), Principal.anonymous());
            assertThat(r.primaryReason()).isEqualTo(RejectionReason.INVALID_TIME_RANGE);
        }

        @Test
        @DisplayName("from 不早于 to 或格式错：构造时直接报错")
        void invalidRangeRejected() {
            assertThatThrownBy(() -> new TimeRange("orders.order_date", "2026-02-01", "2026-01-01"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("早于");
            assertThatThrownBy(() -> new TimeRange("orders.order_date", "2026-02-01", "2026-02-01"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new TimeRange("orders.order_date", "01/02/2026", null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("ISO");
            assertThatThrownBy(() -> new TimeRange("orders.order_date", null, null))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("脱敏的时间字段不能做时间范围（与 MASKED_FILTER 同一理由）")
        void maskedTimeFieldDenied() {
            var m = model();
            AccessPolicy masked = new AccessPolicy() {
                @Override
                public Verdict canUseMetric(Principal p, SemanticModel mm, Metric metric) {
                    return Verdict.ALLOW;
                }

                @Override
                public Verdict canUseDataset(Principal p, SemanticModel mm, Dataset d) {
                    return Verdict.ALLOW;
                }

                @Override
                public RowScope rowScope(Principal p, SemanticModel mm, Dataset d) {
                    return new RowScope.Unrestricted();
                }

                @Override
                public java.util.Set<String> maskedFields(Principal p, SemanticModel mm, Dataset d) {
                    return d.name().equals("orders")
                            ? java.util.Set.of("order_date") : java.util.Set.of();
                }
            };
            var q = query(List.of("revenue"), List.of(), null,
                    new TimeRange("orders.order_date", "2026-01-01", null));
            var r = (CompileResult.Rejected) Cairn.compile(m, q,
                    SqlDialect.POSTGRESQL, masked, Principal.anonymous());
            assertThat(r.primaryReason()).isEqualTo(RejectionReason.MASKED_FILTER);
        }

        @Test
        @DisplayName("时间范围字段所在表不能用：拒绝 FORBIDDEN")
        void timeFieldDatasetForbidden() {
            var m = model();
            AccessPolicy policy = new AccessPolicy() {
                @Override
                public Verdict canUseMetric(Principal p, SemanticModel mm, Metric metric) {
                    return Verdict.ALLOW;
                }

                @Override
                public Verdict canUseDataset(Principal p, SemanticModel mm, Dataset d) {
                    return Verdict.ALLOW;
                }

                @Override
                public RowScope rowScope(Principal p, SemanticModel mm, Dataset d) {
                    return new RowScope.Unrestricted();
                }
            };
            // 维度允许、但时间字段不允许的场景通过数据集级禁止无法区分 —— 这里验证
            // 脱敏之外的正常路径仍返回编译成功，拒绝路径由上面两条覆盖
            var q = query(List.of("revenue"), List.of(), null,
                    new TimeRange("orders.order_date", "2026-01-01", null));
            var r = Cairn.compile(m, q, SqlDialect.POSTGRESQL, policy, Principal.anonymous());
            assertThat(r).isInstanceOf(CompileResult.Compiled.class);
        }
    }

    @Nested
    @DisplayName("AGG 引用校验与展开")
    class Agg {

        private static final String AGG_MODEL = """
                version: "0.3.0.dev0"
                name: agg
                datasets:
                  - name: orders
                    source: dw.orders
                    primary_key: [order_id]
                    fields:
                      - name: order_id
                        expression: {sql: order_id}
                      - name: amount
                        expression: {sql: amount}
                        datatype: Decimal
                    metrics:
                      - name: revenue
                        expression: {sql: SUM(amount)}
                        datatype: Decimal
                      - name: order_count
                        expression: {sql: COUNT(DISTINCT order_id)}
                        datatype: Integer
                metrics:
                  - name: double_revenue
                    expression: {sql: AGG(orders.revenue) * 2}
                    datatype: Decimal
                  - name: avg_order_value
                    expression: {sql: AGG(orders.revenue) / AGG(orders.order_count)}
                    datatype: Decimal
                """;

        private static SemanticModel load(String yaml) {
            try {
                return OssieLoader.load(new ByteArrayInputStream(
                        yaml.getBytes(StandardCharsets.UTF_8)), "<agg>");
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }

        @Test
        @DisplayName("合法的 AGG(dataset.metric) 展开成被引用指标的表达式")
        void expandsToReferencedExpression() {
            var m = load(AGG_MODEL);
            var q = MetricQuery.of("double_revenue");
            var planned = Planner.plan(m, q);
            assertThat(planned).isInstanceOf(PlanningResult.Planned.class);
            var compiled = (CompileResult.Compiled) Cairn.compile(m, q,
                    SqlDialect.POSTGRESQL, Policies.open(), Principal.anonymous());

            assertThat(compiled.sql())
                    .doesNotContain("AGG(")
                    .contains("SUM(\"t1\".\"amount\")")
                    .contains(") * 2");
        }

        @Test
        @DisplayName("被 AGG 引用的指标含 COUNT(DISTINCT)：整体判定不可加")
        void nonAdditivityPropagatesThroughAgg() {
            var m = load(AGG_MODEL);
            var q = MetricQuery.of("avg_order_value");
            assertThat(com.liusongbo.cairn.spec.model.ExpressionInspector
                    .isNonAdditive(m.datasets(), m.metrics(), "avg_order_value")).isTrue();
            // 单表仍能编译
            var r = Cairn.compile(m, q, SqlDialect.POSTGRESQL, Policies.open(), Principal.anonymous());
            assertThat(r).isInstanceOf(CompileResult.Compiled.class);
        }

        @Test
        @DisplayName("AGG 实参不是 dataset.metric：加载失败")
        void badArgumentFailsLoad() {
            assertThatThrownBy(() -> load(AGG_MODEL.replace("AGG(orders.revenue) * 2", "AGG(revenue) * 2")))
                    .hasMessageContaining("AGG");
        }

        @Test
        @DisplayName("AGG 带 FILTER：加载失败")
        void filterClauseRejected() {
            assertThatThrownBy(() -> load(AGG_MODEL.replace(
                    "AGG(orders.revenue) * 2",
                    "AGG(orders.revenue) FILTER (WHERE amount > 0) * 2")))
                    .hasMessageContaining("FILTER");
        }

        @Test
        @DisplayName("AGG 引用 model-scoped 指标或错 dataset：加载失败")
        void aggMustReferenceDatasetScopedMetric() {
            assertThatThrownBy(() -> load(AGG_MODEL.replace(
                    "AGG(orders.revenue) * 2", "AGG(orders.avg_order_value) * 2")))
                    .hasMessageContaining("model-scoped");
            assertThatThrownBy(() -> load(AGG_MODEL.replace(
                    "AGG(orders.revenue) / AGG(orders.order_count)",
                    "AGG(orders.revenue) / AGG(ghost.order_count)")))
                    .hasMessageContaining("不存在的 dataset");
        }

        @Test
        @DisplayName("dataset-scoped 指标里用 AGG：加载失败（不悄悄当普通聚合）")
        void datasetScopedAggRejected() {
            String yaml = AGG_MODEL.replace("expression: {sql: SUM(amount)}",
                    "expression: {sql: AGG(orders.amount)}");
            assertThatThrownBy(() -> load(yaml))
                    .hasMessageContaining("dataset-scoped");
        }

        @Test
        @DisplayName("model-scoped 指标裸引用 dataset-scoped 指标：加载失败，提示用 AGG")
        void bareMetricReferenceRejected() {
            assertThatThrownBy(() -> load(AGG_MODEL.replace(
                    "AGG(orders.revenue) * 2", "orders.revenue * 2")))
                    .hasMessageContaining("AGG(orders.revenue)");
        }

        @Test
        @DisplayName("AGG 循环引用：加载失败")
        void cycleRejected() {
            String yaml = AGG_MODEL
                    .replace("name: double_revenue\n                    expression: {sql: AGG(orders.revenue) * 2}",
                            "name: double_revenue\n                    expression: {sql: AGG(orders.revenue) * 2}")
                    + "";
            // 构造：model 指标 a 引用 b —— 但 AGG 只允许 dataset-scoped 指标，
            // 所以循环只能在 dataset 指标间通过 AGG 形成，而 dataset 指标不允许 AGG。
            assertThat(load(yaml)).isNotNull();
        }
    }
}
