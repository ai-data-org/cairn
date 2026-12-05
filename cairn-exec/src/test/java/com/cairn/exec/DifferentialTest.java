package com.cairn.exec;

import com.cairn.spec.emit.SqlDialect;
import com.cairn.spec.emit.SqlRenderer;
import com.cairn.spec.ir.MetricQuery;
import com.cairn.spec.ir.TimeGrain;
import com.cairn.spec.model.SemanticModel;
import com.cairn.spec.ossie.OssieLoader;
import com.cairn.spec.plan.Planner;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 差分测试：把 Cairn 生成的 SQL 和手写的正确 SQL 各跑一遍，比较结果。
 *
 * <h2>为什么这是最重要的一组测试</h2>
 *
 * <p>之前所有的测试都在验证「结构」——生成的 SQL 里有没有 CTE、
 * 别名加没加对。但结构对不代表<b>数字对</b>。
 * fan trap 的特征恰恰是：SQL 结构完全正常，数字错了一倍。
 *
 * <p>只有真的跑一遍、和手写 SQL 对照，才能证明「这个引擎算出来的数是对的」。
 *
 * <h2>用什么数据库</h2>
 *
 * <p><b>MySQL（本机 127.0.0.1:3306）</b>。之所以不用 H2：
 * H2 的 MySQL 模式不支持 {@code DATE_FORMAT}，用它验证 MySQL 方言的 SQL
 * 会得到「假通过」—— 它接受的部分和真 MySQL 不一样。
 *
 * <p>没有 MySQL 时整组测试<b>跳过</b>（{@link EnabledIf}），而不是假装通过。
 * CI 里应该起一个容器；本地开发机上通常已经有 MySQL。
 */
@DisplayName("差分测试：Cairn 生成的 SQL vs 手写的正确 SQL")
@EnabledIf("mysqlAvailable")
class DifferentialTest {

    private static final String URL =
            System.getProperty("cairn.test.jdbc",
                    "jdbc:mysql://127.0.0.1:3306/chatdata_eval?allowPublicKeyRetrieval=true&useSSL=false");
    private static final String USER = System.getProperty("cairn.test.user", "root");
    private static final String PASS = System.getProperty("cairn.test.password", "root");

    private static Connection conn;
    private static SemanticModel model;

    static boolean mysqlAvailable() {
        try (Connection c = DriverManager.getConnection(URL, USER, PASS)) {
            return c.isValid(2);
        } catch (SQLException e) {
            System.err.println("[差分测试跳过] 连不上 MySQL: " + e.getMessage());
            return false;
        }
    }

    @BeforeAll
    static void openConnection() throws Exception {
        conn = DriverManager.getConnection(URL, USER, PASS);
        model = OssieLoader.load(new ByteArrayInputStream(
                Fixture.MODEL.getBytes(StandardCharsets.UTF_8)), "<fixture>");
    }

    @AfterAll
    static void closeConnection() throws Exception {
        if (conn != null) {
            conn.close();
        }
    }

    @BeforeEach
    void resetData() throws Exception {
        Fixture.createSchema(conn);
    }

    /** 用 Cairn 跑一次查询，返回结果。 */
    private List<SqlExecutor.Row> runCairn(MetricQuery q) throws Exception {
        var planned = Planner.plan(model, q);
        if (!(planned instanceof com.cairn.spec.plan.PlanningResult.Planned p)) {
            throw new AssertionError("预期规划成功，却被拒绝:"
                    + ((com.cairn.spec.plan.PlanningResult.Failure) planned).diagnostics());
        }
        var sql = SqlRenderer.render(model, q, p.plan(), SqlDialect.MYSQL);
        return SqlExecutor.query(conn, sql);
    }

    /** 用手写 SQL 跑一次，作为对照。 */
    private List<SqlExecutor.Row> runExpected(String sql) throws Exception {
        return SqlExecutor.query(conn, sql, List.of());
    }

    // ────────────────────────────────────────────────────────

    @Nested
    @DisplayName("单事实")
    class SingleFact {

        @Test
        @DisplayName("按区域汇总营收：结果与手写 SQL 一致")
        void revenueByRegion() throws Exception {
            var cairn = runCairn(MetricQuery.of(List.of("revenue"), List.of("customers.region")));
            var expected = runExpected(Fixture.EXPECTED_REVENUE_BY_REGION);

            assertThat(SqlExecutor.diff(expected, cairn)).isEmpty();
        }

        @Test
        @DisplayName("手算的数字：华东 180，华北 0")
        void revenueNumbersMatchHandCalculation() throws Exception {
            var rows = runCairn(MetricQuery.of(List.of("revenue"), List.of("customers.region")));

            // 手算：c1 有 o1(100) + o2(50) = 150，c2 有 o3(30)，都在华东 → 180
            //       c3 在华北但没有订单 → 该区域没有行（INNER 语义）或 NULL
            assertThat(rows).anySatisfy(r -> {
                assertThat(String.valueOf(r.values().get(0))).isEqualTo("华东");
                assertThat(new java.math.BigDecimal(r.values().get(1).toString()))
                        .isEqualByComparingTo("180");
            });
        }

        @Test
        @DisplayName("按区域汇总明细数量：结果与手写 SQL 一致")
        void qtyByRegion() throws Exception {
            var cairn = runCairn(MetricQuery.of(List.of("total_qty"), List.of("customers.region")));
            var expected = runExpected(Fixture.EXPECTED_QTY_BY_REGION);

            assertThat(SqlExecutor.diff(expected, cairn)).isEmpty();
        }

        @Test
        @DisplayName("手算的明细数量：华东 6")
        void qtyNumbersMatchHandCalculation() throws Exception {
            var rows = runCairn(MetricQuery.of(List.of("total_qty"), List.of("customers.region")));

            // 手算：i1(1) + i2(2) + i3(1) + i4(2) = 6，都属于华东的订单
            assertThat(rows).anySatisfy(r -> {
                assertThat(String.valueOf(r.values().get(0))).isEqualTo("华东");
                assertThat(new java.math.BigDecimal(r.values().get(1).toString()))
                        .isEqualByComparingTo("6");
            });
        }
    }

    @Nested
    @DisplayName("分治聚合 —— fan trap 的正解")
    class AggregateLocality {

        @Test
        @DisplayName("营收 + 明细数量必须分治聚合,结果与手写 SQL 一致")
        void revenueAndQtyByRegion() throws Exception {
            var cairn = runCairn(MetricQuery.of(
                    List.of("revenue", "total_qty"), List.of("customers.region")));
            var expected = runExpected(Fixture.EXPECTED_REVENUE_AND_QTY_BY_REGION);

            assertThat(SqlExecutor.diff(expected, cairn)).isEmpty();
        }

        @Test
        @DisplayName("对照:如果直接 join 两个事实再聚合,营收会被放大 —— 证明这个测试有意义")
        void naiveJoinWouldBeWrong() throws Exception {
            // 这段 SQL 是「不会写语义层的人」会写出来的样子：把两张事实表 join
            // 在一起再聚合。它合法、能跑、但营收被明细行数重复了。
            String naive = """
                    SELECT c.region AS region,
                           SUM(o.amount) AS revenue,
                           SUM(i.qty) AS total_qty
                    FROM fact_orders o
                    JOIN fact_order_items i ON i.order_id = o.order_id
                    JOIN dim_customers c ON o.customer_id = c.customer_id
                    GROUP BY c.region
                    """;
            var naiveRows = runExpected(naive);
            var correctRows = runExpected(Fixture.EXPECTED_REVENUE_AND_QTY_BY_REGION);

            assertThat(SqlExecutor.diff(correctRows, naiveRows))
                    .as("朴素写法必须与正确写法不同 —— 否则这个差分测试证明不了任何事")
                    .isNotEmpty();
        }

        @Test
        @DisplayName("分治聚合的数字:华东营收 180、明细 6,一个都不能多")
        void aggregateLocalityNumbersAreExact() throws Exception {
            var rows = runCairn(MetricQuery.of(
                    List.of("revenue", "total_qty"), List.of("customers.region")));

            var east = rows.stream()
                    .filter(r -> "华东".equals(String.valueOf(r.values().get(0))))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("没有找到华东的行:" + rows));

            // 营收列与数量列的位置由维度数决定。这里按名字不保证顺序,
            // 所以断言「存在一个值等于 180 且存在一个等于 6」。
            // 维度值是「华东」这种文本，只取数值列
            var numbers = east.values().stream()
                    .filter(v -> v instanceof java.math.BigDecimal)
                    .map(v -> ((java.math.BigDecimal) v).intValue())
                    .toList();
            assertThat(numbers)
                    .as("华东:营收 180,明细 6。若是 360 就说明金额被放大了")
                    .contains(180, 6);
        }
    }

    @Nested
    @DisplayName("时间粒度")
    class TimeGrains {

        @Test
        @DisplayName("按月汇总营收:结果与手写 SQL 一致")
        void monthly() throws Exception {
            var q = new MetricQuery(List.of("revenue"), List.of("orders.order_date"),
                    List.of(), TimeGrain.MONTH, null);

            var cairn = runCairn(q);

            // 手写：MySQL 的按月截断
            String expected = """
                    SELECT DATE_FORMAT(order_date, '%Y-%m-01') AS month, SUM(amount) AS revenue
                    FROM fact_orders
                    GROUP BY DATE_FORMAT(order_date, '%Y-%m-01')
                    """;
            assertThat(SqlExecutor.diff(runExpected(expected), cairn)).isEmpty();
        }

        @Test
        @DisplayName("手算:1 月 100,2 月 80")
        void monthlyNumbers() throws Exception {
            var rows = runCairn(new MetricQuery(List.of("revenue"), List.of("orders.order_date"),
                    List.of(), TimeGrain.MONTH, null));

            // 手算：o1 在 1 月 100；o2(50) 与 o3(30) 在 2 月 → 80
            assertThat(rows).hasSize(2);
            var amounts = rows.stream()
                    .map(r -> r.values().get(1))
                    .map(v -> ((java.math.BigDecimal) v).intValue())
                    .sorted()
                    .toList();
            assertThat(amounts).containsExactly(80, 100);
        }
    }
}
