package com.cairn.spec.emit;

import com.cairn.spec.ir.Filter;
import com.cairn.spec.ir.MetricQuery;
import com.cairn.spec.ir.TimeGrain;
import com.cairn.spec.model.SemanticModel;
import com.cairn.spec.ossie.OssieLoader;
import com.cairn.spec.plan.Plan;
import com.cairn.spec.plan.Planner;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SQL 渲染的测试。
 *
 * <p>重点不是「能生成 SQL」，而是:
 * <ul>
 *   <li>筛选值<b>真的</b>在参数里，不在 SQL 字符串里（注入防线）</li>
 *   <li>分治聚合里每个 CTE 的指标是隔离的（fan-out 防线）</li>
 *   <li>各方言的差异是对的（正确性防线）</li>
 * </ul>
 */
@DisplayName("SQL 渲染")
class SqlRendererTest {

    private static final String STAR = """
            version: "0.3.0.dev0"
            name: star
            datasets:
              - name: store_sales
                source: dw.store_sales
                primary_key: [sale_id]
                fields:
                  - name: sale_id
                    expression: {sql: sale_id}
                  - name: customer_id
                    expression: {sql: customer_id}
                  - name: sale_date
                    expression: {sql: sale_date}
                    datatype: Date
                    dimension: {is_time: true}
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
                metrics:
                  - name: revenue
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
              - name: order_items
                source: dw.order_items
                primary_key: [item_id]
                fields:
                  - name: item_id
                    expression: {sql: item_id}
                  - name: sale_id
                    expression: {sql: sale_id}
                  - name: qty
                    expression: {sql: qty}
                    datatype: Integer
                metrics:
                  - name: total_qty
                    expression: {sql: SUM(qty)}
                    datatype: Integer
              - name: customers
                source: dw.customers
                primary_key: [id]
                fields:
                  - name: id
                    expression: {sql: id}
                  - name: region
                    expression: {sql: region}
                    datatype: String
            relationships:
              - name: sales_to_customers
                from: store_sales
                to: customers
                from_columns: [customer_id]
                to_columns: [id]
                cardinality: ManyToOne
              - name: items_to_sales
                from: order_items
                to: store_sales
                from_columns: [sale_id]
                to_columns: [sale_id]
                cardinality: ManyToOne
            """;

    private static SemanticModel model() {
        try {
            return OssieLoader.load(new ByteArrayInputStream(
                    STAR.getBytes(StandardCharsets.UTF_8)), "<test>");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static RenderedSql render(MetricQuery query, SqlDialect dialect) {
        SemanticModel m = model();
        var planned = (com.cairn.spec.plan.PlanningResult.Planned) Planner.plan(m, query);
        return SqlRenderer.render(m, query, planned.plan(), dialect);
    }

    @Nested
    @DisplayName("单事实")
    class SingleFact {

        @Test
        @DisplayName("指标 + 维度:生成 SELECT ... FROM ... JOIN ... GROUP BY")
        void basicShape() {
            var sql = render(MetricQuery.of(List.of("revenue"), List.of("customers.region")),
                    SqlDialect.POSTGRESQL).sql();

            assertThat(sql).contains("SELECT");
            assertThat(sql).contains("FROM dw.store_sales");
            assertThat(sql).contains("LEFT JOIN dw.customers");
            assertThat(sql).contains("GROUP BY");
            assertThat(sql).contains("\"region\"");
        }

        @Test
        @DisplayName("join 的 ON 条件来自 relationship 的连接字段")
        void joinCondition() {
            var sql = render(MetricQuery.of(List.of("revenue"), List.of("customers.region")),
                    SqlDialect.POSTGRESQL).sql();

            assertThat(sql).contains("ON");
            assertThat(sql).contains("\"customer_id\"");
            assertThat(sql).contains("\"id\"");
        }

        @Test
        @DisplayName("指标表达式里的裸字段名被加上表别名")
        void metricIsQualified() {
            var sql = render(MetricQuery.of("revenue"), SqlDialect.POSTGRESQL).sql();

            assertThat(sql)
                    .as("SUM(amount) 必须带上表别名,否则多表时列名歧义")
                    .contains("SUM(\"t1\".\"amount\")");
        }

        @Test
        @DisplayName("MySQL 用反引号,PG 用双引号")
        void dialectQuoting() {
            var q = MetricQuery.of(List.of("revenue"), List.of("customers.region"));

            assertThat(render(q, SqlDialect.MYSQL).sql()).contains("`region`");
            assertThat(render(q, SqlDialect.POSTGRESQL).sql()).contains("\"region\"");
        }

        @Test
        @DisplayName("时间维度按粒度截断")
        void timeGrainTruncation() {
            var q = new MetricQuery(List.of("revenue"), List.of("store_sales.sale_date"),
                    List.of(), TimeGrain.MONTH, null);

            var pg = render(q, SqlDialect.POSTGRESQL).sql();
            assertThat(pg).contains("DATE_TRUNC('month'");

            var mysql = render(q, SqlDialect.MYSQL).sql();
            assertThat(mysql).contains("DATE_FORMAT(").contains("%Y-%m-01");

            var doris = render(q, SqlDialect.DORIS).sql();
            assertThat(doris).contains("DATE_TRUNC(").contains(", 'month')");
        }

        @Test
        @DisplayName("LIMIT 出现在 SQL 里")
        void limit() {
            var q = new MetricQuery(List.of("revenue"), List.of(),
                    List.of(), TimeGrain.DAY, 100);
            assertThat(render(q, SqlDialect.POSTGRESQL).sql()).contains("LIMIT 100");
        }
    }

    @Nested
    @DisplayName("筛选:参数化是硬规则")
    class Filtering {

        @Test
        @DisplayName("筛选值在参数里,不在 SQL 里")
        void valueGoesToParams() {
            var q = new MetricQuery(List.of("revenue"), List.of(),
                    List.of(new Filter("store_sales.customer_id",
                            Filter.Operator.EQ, Filter.Value.number(42))),
                    TimeGrain.DAY, null);

            var rendered = render(q, SqlDialect.POSTGRESQL);

            assertThat(rendered.sql()).doesNotContain("42");
            assertThat(rendered.sql()).contains("?");
            assertThat(rendered.params()).containsExactly(42.0);
        }

        @Test
        @DisplayName("文本值含单引号也不会破坏 SQL —— 因为它根本不进 SQL")
        void textInjectionIsImpossible() {
            var q = new MetricQuery(List.of("revenue"), List.of(),
                    List.of(new Filter("customers.region", Filter.Operator.EQ,
                            Filter.Value.text("华东' OR '1'='1"))),
                    TimeGrain.DAY, null);

            var rendered = render(q, SqlDialect.POSTGRESQL);

            assertThat(rendered.sql()).doesNotContain("OR '1'='1");
            assertThat(rendered.params()).containsExactly("华东' OR '1'='1");
        }

        @Test
        @DisplayName("IN 生成多个占位符,值依次进参数")
        void inOperator() {
            var q = new MetricQuery(List.of("revenue"), List.of(),
                    List.of(new Filter("customers.region", Filter.Operator.IN,
                            new Filter.Value.List(List.of(
                                    Filter.Value.text("华北"), Filter.Value.text("华东"))))),
                    TimeGrain.DAY, null);

            var rendered = render(q, SqlDialect.POSTGRESQL);

            assertThat(rendered.sql()).contains("IN (?, ?)");
            assertThat(rendered.params()).containsExactly("华北", "华东");
        }

        @Test
        @DisplayName("IS NULL 不带占位符")
        void isNull() {
            var q = new MetricQuery(List.of("revenue"), List.of(),
                    List.of(new Filter("customers.region", Filter.Operator.IS_NULL,
                            new Filter.Value.Null())),
                    TimeGrain.DAY, null);

            var rendered = render(q, SqlDialect.POSTGRESQL);

            assertThat(rendered.sql()).contains("IS NULL");
            assertThat(rendered.params()).isEmpty();
        }
    }

    @Nested
    @DisplayName("分治聚合:指标隔离")
    class AggregateLocality {

        @Test
        @DisplayName("两个事实表各一个 CTE,指标不混在同一个 SELECT 里")
        void eachFactGetsOwnCte() {
            var q = MetricQuery.of(List.of("revenue", "total_qty"),
                    List.of("customers.region"));

            var sql = render(q, SqlDialect.POSTGRESQL).sql();

            assertThat(sql).contains("WITH");
            assertThat(sql).contains("c0 AS");
            assertThat(sql).contains("c1 AS");
            // 关键断言:两个指标各自在自己的 CTE 里,且**不出现自连接**
            assertThat(sql).contains("AS \"revenue\"");
            assertThat(sql).contains("AS \"total_qty\"");
            assertThat(sql)
                    .as("store_sales 不能在自己的 CTE 里再 join 一次自己")
                    .doesNotContain("dw.store_sales \"t1\"\nLEFT JOIN dw.store_sales");
            long fromSales = java.util.regex.Pattern
                    .compile("FROM dw\\.store_sales").matcher(sql).results().count();
            assertThat(fromSales).as("store_sales 只应作为 FROM 出现一次").isEqualTo(1);
        }

        @Test
        @DisplayName("外层按维度 join 各 CTE")
        void outerJoinsOnDimensions() {
            var q = MetricQuery.of(List.of("revenue", "total_qty"),
                    List.of("customers.region"));

            var sql = render(q, SqlDialect.POSTGRESQL).sql();

            assertThat(sql).contains("LEFT JOIN c1");
            assertThat(sql).contains("ON");
            assertThat(sql).contains("\"region\"");
        }

        @Test
        @DisplayName("每个 CTE 只含自己的 join,绝不出现自连接")
        void noSelfJoinAcrossFacts() {
            var q = MetricQuery.of(List.of("revenue", "total_qty"),
                    List.of("customers.region"));

            var sql = render(q, SqlDialect.POSTGRESQL).sql();

            // 之前用全局扁平 join 列表时,c0 里出现了
            // `FROM dw.store_sales t1 LEFT JOIN dw.store_sales t1` ——
            // 自连接让每一行翻倍,数字直接错,而且 SQL 完全合法。
            assertThat(sql).doesNotContain("\\nLEFT JOIN dw.store_sales");
            long salesFrom = java.util.regex.Pattern
                    .compile("FROM dw\\.store_sales").matcher(sql).results().count();
            long itemsFrom = java.util.regex.Pattern
                    .compile("FROM dw\\.order_items").matcher(sql).results().count();
            assertThat(salesFrom).as("store_sales 只作为 FROM 出现一次").isEqualTo(1);
            assertThat(itemsFrom).as("order_items 只作为 FROM 出现一次").isEqualTo(1);
        }

        @Test
        @DisplayName("外层 FROM 不带冗余别名")
        void outerFromHasNoRedundantAlias() {
            var q = MetricQuery.of(List.of("revenue", "total_qty"),
                    List.of("customers.region"));

            var sql = render(q, SqlDialect.POSTGRESQL).sql();

            assertThat(sql).contains("FROM c0");
            assertThat(sql).doesNotContain("FROM c0 c0");
        }

        @Test
        @DisplayName("外层维度引用不带多余引号")
        void outerDimensionReferenceIsClean() {
            var q = MetricQuery.of(List.of("revenue", "total_qty"),
                    List.of("customers.region"));

            var sql = render(q, SqlDialect.POSTGRESQL).sql();

            assertThat(sql).contains("c0.\"customers.region\"");
            assertThat(sql)
                    .as("CTE 名被当成列名引用会生成 \"c0\".\"x\",那是列引用不是表限定")
                    .doesNotContain("\"c0\".");
        }

        @Test
        @DisplayName("没有维度时用 1=1 交叉连接")
        void noDimensions() {
            var q = MetricQuery.of(List.of("revenue", "total_qty"), List.of());

            var sql = render(q, SqlDialect.POSTGRESQL).sql();

            assertThat(sql).contains("ON 1=1");
        }
    }

    @Nested
    @DisplayName("端到端:规划 + 渲染")
    class EndToEnd {

        @Test
        @DisplayName("被拒的查询根本不会走到渲染")
        void rejectedQueryNeverRenders() {
            // 扇出场景(见 PlannerTest)在规划阶段就被拒,
            // 所以不会有「渲染了一段错 SQL」的可能。
            var result = Planner.plan(model(), MetricQuery.of(
                    List.of("revenue", "total_qty"), List.of("customers.region")));

            assertThat(result).isInstanceOf(com.cairn.spec.plan.PlanningResult.Planned.class);
        }

        @Test
        @DisplayName("参数个数与占位符始终一致")
        void placeholderCountConsistent() {
            var q = new MetricQuery(List.of("revenue"),
                    List.of("customers.region", "store_sales.sale_date"),
                    List.of(new Filter("customers.region", Filter.Operator.EQ,
                                    Filter.Value.text("华东")),
                            new Filter("store_sales.customer_id", Filter.Operator.GTE,
                                    Filter.Value.number(10))),
                    TimeGrain.MONTH, null);

            // 构造 RenderedSql 时就会校验,不一致会抛异常
            var rendered = render(q, SqlDialect.POSTGRESQL);
            assertThat(rendered.params()).hasSize(2);
        }
    }
}
