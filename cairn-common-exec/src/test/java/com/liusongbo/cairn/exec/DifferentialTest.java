package com.liusongbo.cairn.exec;

import com.liusongbo.cairn.spec.emit.SqlRenderer;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.ir.TimeGrain;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import com.liusongbo.cairn.spec.plan.PlanningResult;
import com.liusongbo.cairn.spec.plan.Planner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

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
 * <h2>为什么用参数化而不是两个类</h2>
 *
 * <p>MySQL 与 PG 要验证的是**同一套语义**。分成两个类各写一遍，迟早漂移 ——
 * 漂移的表现可能是「PG 那份少了 fan trap 的用例」，于是 PG 上的错误悄悄通过。
 *
 * <p>断言只有一份，目标库是参数。库不可用时用 {@code assumeTrue} 跳过并打印原因，
 * 而不是假装通过（见 ADR-0005）。
 */
@DisplayName("差分测试")
class DifferentialTest {

    private Connection conn;
    private SemanticModel model;
    private Target target;

    static Target[] targets() {
        return Target.all();
    }

    private void open(Target t) throws Exception {
        this.target = t;
        assumeTrue(t.available(),
                "「" + t.label() + "」不可用，跳过（原因已打印到 stderr）");
        this.conn = t.connector().open();
        t.schema().load(conn);
        this.model = OssieLoader.load(new ByteArrayInputStream(
                Fixture.MODEL.getBytes(StandardCharsets.UTF_8)), "<fixture>");
    }

    @AfterEach
    void close() throws Exception {
        if (conn != null && !conn.isClosed()) {
            conn.close();
        }
    }

    /** 用 Cairn 跑一次查询。 */
    private List<SqlExecutor.Row> runCairn(MetricQuery q) throws Exception {
        var planned = Planner.plan(model, q);
        if (!(planned instanceof PlanningResult.Planned p)) {
            throw new AssertionError("预期规划成功，却被拒绝:"
                    + ((PlanningResult.Failure) planned).diagnostics());
        }
        var sql = SqlRenderer.render(model, q, p.plan(), target.dialect());
        return SqlExecutor.query(conn, sql);
    }

    /** 用手写 SQL 跑一次，作为对照。 */
    private List<SqlExecutor.Row> runExpected(String sql) throws Exception {
        return SqlExecutor.query(conn, sql, List.of());
    }

    // ────────────────────────────────────────────────────────
    // 单事实
    // ────────────────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("按区域汇总营收：与手写 SQL 一致")
    void revenueByRegion(Target t) throws Exception {
        open(t);

        var cairn = runCairn(MetricQuery.of(List.of("revenue"), List.of("customers.region")));
        var expected = runExpected(Fixture.EXPECTED_REVENUE_BY_REGION);

        assertThat(SqlExecutor.diff(expected, cairn)).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("手算的营收：华东 180")
    void revenueNumbers(Target t) throws Exception {
        open(t);

        var rows = runCairn(MetricQuery.of(List.of("revenue"), List.of("customers.region")));

        // 手算：c1 有 o1(100) + o2(50) = 150，c2 有 o3(30)，都在华东 → 180
        assertThat(rows).anySatisfy(r -> {
            assertThat(String.valueOf(r.values().get(0))).isEqualTo("华东");
            assertThat((BigDecimal) r.values().get(1)).isEqualByComparingTo("180");
        });
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("按区域汇总明细数量：与手写 SQL 一致")
    void qtyByRegion(Target t) throws Exception {
        open(t);

        var cairn = runCairn(MetricQuery.of(List.of("total_qty"), List.of("customers.region")));
        var expected = runExpected(Fixture.EXPECTED_QTY_BY_REGION);

        assertThat(SqlExecutor.diff(expected, cairn)).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("手算的明细数量：华东 6")
    void qtyNumbers(Target t) throws Exception {
        open(t);

        var rows = runCairn(MetricQuery.of(List.of("total_qty"), List.of("customers.region")));

        // 手算：i1(1) + i2(2) + i3(1) + i4(2) = 6
        assertThat(rows).anySatisfy(r -> {
            assertThat(String.valueOf(r.values().get(0))).isEqualTo("华东");
            assertThat((BigDecimal) r.values().get(1)).isEqualByComparingTo("6");
        });
    }

    // ────────────────────────────────────────────────────────
    // 分治聚合
    // ────────────────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("营收 + 明细数量必须分治聚合：与手写 SQL 一致")
    void revenueAndQtyByRegion(Target t) throws Exception {
        open(t);

        var cairn = runCairn(MetricQuery.of(
                List.of("revenue", "total_qty"), List.of("customers.region")));
        var expected = runExpected(Fixture.EXPECTED_REVENUE_AND_QTY_BY_REGION);

        assertThat(SqlExecutor.diff(expected, cairn)).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("对照：直接 join 两个事实会让营收翻倍 —— 证明这个测试有意义")
    void naiveJoinWouldBeWrong(Target t) throws Exception {
        open(t);

        // 「不会写语义层的人」会写出来的样子：把两张事实表 join 在一起再聚合。
        // 它合法、能跑，但营收被明细行数重复了。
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

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("分治聚合的数字：华东营收 180、明细 6，一个都不能多")
    void aggregateLocalityNumbers(Target t) throws Exception {
        open(t);

        var rows = runCairn(MetricQuery.of(
                List.of("revenue", "total_qty"), List.of("customers.region")));

        var east = rows.stream()
                .filter(r -> "华东".equals(String.valueOf(r.values().get(0))))
                .findFirst()
                .orElseThrow(() -> new AssertionError("没有找到华东的行:" + rows));

        var numbers = east.values().stream()
                .filter(v -> v instanceof BigDecimal)
                .map(v -> ((BigDecimal) v).intValue())
                .toList();
        assertThat(numbers)
                .as("华东:营收 180,明细 6。若是 360 就说明金额被放大了")
                .contains(180, 6);
    }

    // ────────────────────────────────────────────────────────
    // 时间粒度
    // ────────────────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("按月汇总：与通用写法(EXTRACT)的月份归属一致")
    void monthlyAgainstPortableReference(Target t) throws Exception {
        open(t);

        var cairn = runCairn(new MetricQuery(List.of("revenue"), List.of("orders.order_date"),
                List.of(), TimeGrain.MONTH, null));
        var expected = runExpected(Fixture.EXPECTED_MONTHLY_REVENUE);

        // 关键：对照用 EXTRACT（两库通用），Cairn 用各方言原生的截断函数。
        // 写法完全不同，但月份归属与金额必须一致 —— 这正是要验证的。
        assertThat(monthBuckets(cairn))
                .as("按月分组的结果必须与 EXTRACT 的年份+月份一致")
                .containsExactlyInAnyOrderElementsOf(monthBuckets(expected));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("手算的月度营收：1 月 100，2 月 80")
    void monthlyNumbers(Target t) throws Exception {
        open(t);

        var rows = runCairn(new MetricQuery(List.of("revenue"), List.of("orders.order_date"),
                List.of(), TimeGrain.MONTH, null));

        assertThat(rows).hasSize(2);
        var amounts = rows.stream()
                .map(r -> r.values().get(1))
                .map(v -> ((BigDecimal) v).intValue())
                .sorted()
                .toList();
        assertThat(amounts).containsExactly(80, 100);
    }

    /** 不做方言相关的排序断言：MySQL 与 PG 的日期类型在 getObject 上表现不同。 */
    private static List<String> monthBuckets(List<SqlExecutor.Row> rows) {
        List<String> out = new ArrayList<>();
        for (SqlExecutor.Row r : rows) {
            var values = r.values();
            if (values.size() == 2) {
                out.add(monthOf(values.get(0)) + "=" + intOf(values.get(1)));
            } else if (values.size() == 3) {
                out.add(intOf(values.get(0)) + "-"
                        + String.format("%02d", intOf(values.get(1)))
                        + "=" + intOf(values.get(2)));
            }
        }
        out.sort(null);
        return out;
    }

    /** 从各种日期表示里抽出「YYYY-MM」。 */
    private static String monthOf(Object d) {
        String s = String.valueOf(d);
        // MySQL DATE_FORMAT → "2024-01-01"
        // PG DATE_TRUNC → "2024-01-01 00:00:00+00" 或 "2024-01-01 00:00:00"
        if (s.length() >= 7) {
            return s.substring(0, 7);
        }
        throw new AssertionError("认不出日期格式:" + s);
    }

    private static int intOf(Object v) {
        return ((BigDecimal) v).intValue();
    }
}
