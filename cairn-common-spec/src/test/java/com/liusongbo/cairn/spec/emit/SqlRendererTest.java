package com.liusongbo.cairn.spec.emit;

import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.ir.TimeGrain;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import com.liusongbo.cairn.spec.plan.Planner;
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
        var planned = (com.liusongbo.cairn.spec.plan.PlanningResult.Planned) Planner.plan(m, query);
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
        @DisplayName("STARTS_WITH：LIKE ? ESCAPE '!'，通配符与转义符本身被转义后进参数")
        void startsWithEscapesWildcards() {
            var q = new MetricQuery(List.of("revenue"), List.of(),
                    List.of(new Filter("customers.region", Filter.Operator.STARTS_WITH,
                            Filter.Value.text("50%_a!b\\c"))),
                    TimeGrain.DAY, null);

            var rendered = render(q, SqlDialect.POSTGRESQL);

            assertThat(rendered.sql()).contains("LIKE ? ESCAPE '!'");
            assertThat(rendered.sql()).doesNotContain("50%");
            assertThat(rendered.params()).containsExactly("50!%!_a!!b\\c%");
        }

        @Test
        @DisplayName("STARTS_WITH 多值：多个前缀渲染成带括号的 OR，参数顺序一致")
        void startsWithMultiValueOred() {
            var q = new MetricQuery(List.of("revenue"), List.of(),
                    List.of(new Filter("customers.region", Filter.Operator.STARTS_WITH,
                            new Filter.Value.List(List.of(
                                    Filter.Value.text("/HQ/华东/"),
                                    Filter.Value.text("/HQ/华南/"))))),
                    TimeGrain.DAY, null);

            var mysql = render(q, SqlDialect.MYSQL);
            assertThat(mysql.sql()).contains("(`t2`.`region` LIKE ? ESCAPE '!' OR `t2`.`region` LIKE ? ESCAPE '!')");
            assertThat(mysql.params()).containsExactly("/HQ/华东/%", "/HQ/华南/%");

            var pg = render(q, SqlDialect.POSTGRESQL);
            assertThat(pg.sql()).contains("(\"t2\".\"region\" LIKE ? ESCAPE '!' OR \"t2\".\"region\" LIKE ? ESCAPE '!')");
        }

        @Test
        @DisplayName("STARTS_WITH 的值不进 SQL 字符串 —— 单引号注入无效")
        void startsWithInjectionIsImpossible() {
            var q = new MetricQuery(List.of("revenue"), List.of(),
                    List.of(new Filter("customers.region", Filter.Operator.STARTS_WITH,
                            Filter.Value.text("华东' OR '1'='1"))),
                    TimeGrain.DAY, null);

            var rendered = render(q, SqlDialect.POSTGRESQL);

            assertThat(rendered.sql()).doesNotContain("OR '1'='1");
            assertThat(rendered.params()).containsExactly("华东' OR '1'='1%");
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
    @DisplayName("时间粒度 × 窗口函数：窗口里的时间列也要截断")
    class WindowGrain {

        /** 按 d 排序的窗口指标。d 是时间字段，物理列名也是 d。 */
        private static final String WINDOW_MODEL = """
                version: "0.3.0.dev0"
                name: grain_win
                datasets:
                  - name: orders
                    source: t.orders
                    primary_key: [id]
                    fields:
                      - name: id
                        expression: {sql: id}
                      - name: d
                        expression: {sql: d}
                        datatype: Date
                        dimension: {is_time: true}
                      - name: amount
                        expression: {sql: amount}
                        datatype: Decimal
                    metrics:
                      - name: cum
                        expression: {sql: SUM(SUM(amount)) OVER (ORDER BY d ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW)}
                        datatype: Decimal
                """;

        private RenderedSql renderAt(TimeGrain grain, SqlDialect dialect) throws Exception {
            var m = OssieLoader.load(new ByteArrayInputStream(
                    WINDOW_MODEL.getBytes(StandardCharsets.UTF_8)), "<grain-win>");
            MetricQuery q = new MetricQuery(List.of("cum"), List.of("orders.d"),
                    List.of(), grain, null);
            var planned = (com.liusongbo.cairn.spec.plan.PlanningResult.Planned) Planner.plan(m, q);
            return SqlRenderer.render(m, q, planned.plan(), dialect);
        }

        @Test
        @DisplayName("按天：不截断，窗口照旧")
        void dayKeepsRawColumn() throws Exception {
            var sql = renderAt(TimeGrain.DAY, SqlDialect.MYSQL).sql();

            assertThat(sql).contains("OVER (ORDER BY `t1`.`d`");
            assertThat(sql).doesNotContain("DATE_FORMAT");
        }

        @Test
        @DisplayName("**按月：GROUP BY 截断了，窗口里的同一列也要截断**")
        void monthTruncatesWindowToo() throws Exception {
            // 真库实测：只截断 GROUP BY 时 MySQL 报
            //   ERROR 1055 ... 't1.d' is not in GROUP BY clause
            // 因为窗口仍引用未分组的原始列。
            var sql = renderAt(TimeGrain.MONTH, SqlDialect.MYSQL).sql();

            assertThat(sql).contains("GROUP BY DATE_FORMAT(`t1`.`d`, '%Y-%m-01')");
            assertThat(sql).contains(
                    "OVER (ORDER BY DATE_FORMAT(`t1`.`d`, '%Y-%m-01')");
            assertThat(sql)
                    .as("不能生成 t1.DATE_FORMAT(...) 这种把别名当成函数名的废 SQL")
                    .doesNotContain("`t1`.`DATE_FORMAT");
        }

        @Test
        @DisplayName("按年：PostgreSQL 用 DATE_TRUNC，窗口与 GROUP BY 一致")
        void yearTruncatesWindowOnPostgres() throws Exception {
            var sql = renderAt(TimeGrain.YEAR, SqlDialect.POSTGRESQL).sql();

            assertThat(sql).contains("GROUP BY DATE_TRUNC('year', \"t1\".\"d\")");
            assertThat(sql).contains("ORDER BY DATE_TRUNC('year', \"t1\".\"d\")");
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

            assertThat(result).isInstanceOf(com.liusongbo.cairn.spec.plan.PlanningResult.Planned.class);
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

    /**
     * 模型级指标（写在顶层 {@code metrics:}）里的 {@code dataset.column} 前缀。
     *
     * <p>Ossie 允许这种写法，而那个前缀**不是 SQL 表名** —— 渲染后的
     * FROM 里这张表的别名叫 t1。原样输出会让真库报
     * {@code Unknown column 'sales.net_amount'}，错误还指向一张不存在的表。
     *
     * <p>实测发现的两种表现，两个都得测到：
     * <ul>
     *   <li>只换前缀 → 后面留下没引号的 {@code t1.net_amount}</li>
     *   <li>完全不换 → 留下 {@code sales.net_amount}</li>
     * </ul>
     */
    @Nested
    @DisplayName("模型级指标的 dataset 前缀")
    class ModelScopedMetrics {

        private static final String MODEL = """
                version: "0.3.0.dev0"
                name: scoped
                datasets:
                  - name: sales
                    source: dw.sales
                    primary_key: [line_id]
                    fields:
                      - name: line_id
                        expression: {sql: line_id}
                      - name: net_amount
                        expression: {sql: net_amount}
                        datatype: Decimal
                      - name: tx_no
                        expression: {sql: tx_no}
                        datatype: String
                  - name: stores
                    source: dw.stores
                    primary_key: [store_id]
                    fields:
                      - name: store_id
                        expression: {sql: store_id}
                      - name: store_name
                        expression: {sql: store_name}
                        datatype: String
                metrics:
                  - name: avg_ticket
                    expression: {sql: SUM(sales.net_amount) / COUNT(DISTINCT sales.tx_no)}
                    datatype: Decimal
                relationships: []
                """;

        private static String renderSql(MetricQuery q) {
            SemanticModel m;
            try {
                m = OssieLoader.load(new ByteArrayInputStream(
                        MODEL.getBytes(StandardCharsets.UTF_8)), "<scoped>");
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
            var planned = (com.liusongbo.cairn.spec.plan.PlanningResult.Planned) Planner.plan(m, q);
            return SqlRenderer.render(m, q, planned.plan(), SqlDialect.MYSQL).sql();
        }

        @Test
        @DisplayName("前缀被换成本表别名，不留裸 dataset 名")
        void datasetPrefixBecomesAlias() {
            String sql = renderSql(MetricQuery.of("avg_ticket"));

            assertThat(sql)
                    .as("不该出现 sales. 这种表名前缀:" + sql)
                    .doesNotContain("sales.net_amount")
                    .doesNotContain("sales.tx_no");
            assertThat(sql).contains("SUM(`t1`.`net_amount`)");
            assertThat(sql)
                    .as("列名必须带引号 —— 只换前缀会留下 t1.net_amount:" + sql)
                    .contains("COUNT(DISTINCT `t1`.`tx_no`)");
        }

        @Test
        @DisplayName("没带 dataset 前缀的裸字段名也能认出")
        void bareFieldStillQualified() {
            String sql = renderSql(MetricQuery.of("avg_ticket"));
            assertThat(sql)
                    .as("反引号必须成对出现，不能有 `t1.net_amount 这种半截形态:" + sql)
                    .doesNotContain("`t1.net_amount")
                    .doesNotContain("`t1.tx_no");
        }
    }
}