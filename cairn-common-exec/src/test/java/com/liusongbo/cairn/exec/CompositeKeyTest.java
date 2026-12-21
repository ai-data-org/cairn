package com.liusongbo.cairn.exec;

import com.liusongbo.cairn.spec.emit.SqlRenderer;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import com.liusongbo.cairn.spec.plan.PlanningResult;
import com.liusongbo.cairn.spec.plan.Planner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 复合键的差分测试。
 *
 * <h2>这一组补的是什么</h2>
 *
 * <p>前两个夹具的连接键全是单列，渲染器里拼 ON 条件的那段循环
 * 从没跑过 {@code i > 0} —— 复合键这条路径没有任何验证。
 *
 * <p>复合键写错的后果很特别：<b>SQL 语法完全正确，只是连错行</b>。
 * 漏掉一列连接条件，不同国家的同名区域编码会串在一起，
 * 数字看着合理，错在分组。
 */
@DisplayName("复合键差分测试")
class CompositeKeyTest {

    private Connection conn;
    private SemanticModel model;
    private Target target;

    static Target[] targets() {
        return Target.all();
    }

    private void open(Target t) throws Exception {
        this.target = t;
        assumeTrue(t.available(), "「" + t.label() + "」不可用，跳过");
        this.conn = t.connector().open();
        t.schemaForComposite().load(conn);
        this.model = OssieLoader.load(new ByteArrayInputStream(
                CompositeKeyFixture.MODEL.getBytes(StandardCharsets.UTF_8)), "<composite>");
    }

    @AfterEach
    void close() throws Exception {
        if (conn != null && !conn.isClosed()) {
            conn.close();
        }
    }

    private List<SqlExecutor.Row> runCairn(MetricQuery q) throws Exception {
        var planned = Planner.plan(model, q);
        if (!(planned instanceof PlanningResult.Planned p)) {
            throw new AssertionError("预期规划成功，却被拒绝:"
                    + ((PlanningResult.Failure) planned).diagnostics());
        }
        return SqlExecutor.query(conn,
                SqlRenderer.render(model, q, p.plan(), target.dialect()));
    }

    private List<SqlExecutor.Row> runExpected(String sql) throws Exception {
        return SqlExecutor.query(conn, sql, List.of());
    }

    private String sqlOf(MetricQuery q) {
        var planned = (PlanningResult.Planned) Planner.plan(model, q);
        return SqlRenderer.render(model, q, planned.plan(), target.dialect()).sql();
    }

    // ────────────────────────────────────────────────────────
    // ON 条件必须带全部列
    // ────────────────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("复合键的 ON 条件包含两列，不是一列")
    void joinConditionHasBothColumns(Target t) throws Exception {
        open(t);

        var sql = sqlOf(MetricQuery.of(List.of("revenue"), List.of("regions.region_name")));

        // 两个列名都要出现在 ON 里。只出现 region_code 说明复合键被压成了单列。
        assertThat(sql).contains("region_code").contains("country_code");
        // 而且要有 AND —— 两个等式必须同时成立
        assertThat(sql)
                .as("复合键的 ON 条件必须是 AND 连接的两段:" + sql)
                .containsPattern("region_code\\W+=\\W+.*AND.*country_code");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("复合键正确时，按区域汇总与手写 SQL 一致")
    void revenueByRegion(Target t) throws Exception {
        open(t);

        var cairn = runCairn(MetricQuery.of(List.of("revenue"), List.of("regions.region_name")));
        var expected = runExpected(CompositeKeyFixture.EXPECTED_REVENUE_BY_REGION);

        assertThat(SqlExecutor.diff(expected, cairn)).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("复合键的数字：华东 150、华北 30")
    void revenueNumbers(Target t) throws Exception {
        open(t);

        var rows = runCairn(MetricQuery.of(List.of("revenue"), List.of("regions.region_name")));

        // 手算：华东 = o1(100) + o2(50) = 150；华北 = o3(30) = 30；关东 = o4(70) = 70
        assertThat(rows).hasSize(3);
        var byRegion = new java.util.HashMap<String, BigDecimal>();
        for (var r : rows) {
            byRegion.put(String.valueOf(r.values().get(0)), (BigDecimal) r.values().get(1));
        }
        assertThat(byRegion.get("华东")).isEqualByComparingTo("150");
        assertThat(byRegion.get("华北")).isEqualByComparingTo("30");
        assertThat(byRegion.get("关东")).isEqualByComparingTo("70");
    }

    // ────────────────────────────────────────────────────────
    // 复合主键的明细表
    // ────────────────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("复合主键的明细表：三跳 join 仍然正确")
    void qtyByRegion(Target t) throws Exception {
        open(t);

        var cairn = runCairn(MetricQuery.of(List.of("line_qty"), List.of("regions.region_name")));
        var expected = runExpected(CompositeKeyFixture.EXPECTED_QTY_BY_REGION);

        assertThat(SqlExecutor.diff(expected, cairn)).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("复合主键的数字：华东明细 6（o1 有两条明细，不能被漏掉）")
    void qtyNumbers(Target t) throws Exception {
        open(t);

        var rows = runCairn(MetricQuery.of(List.of("line_qty"), List.of("regions.region_name")));

        var east = rows.stream()
                .filter(r -> "华东".equals(String.valueOf(r.values().get(0))))
                .findFirst().orElseThrow(() -> new AssertionError("没有华东:" + rows));
        assertThat((BigDecimal) east.values().get(1))
                .as("o1 有明细 2+3，o2 有 1 → 6。若为 3 说明漏了 line_no")
                .isEqualByComparingTo("6");
    }

    // ────────────────────────────────────────────────────────
    // 分治聚合 + 复合键
    // ────────────────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("分治聚合里，两个 CTE 的复合键 join 都要正确")
    void aggregateLocalityWithCompositeKeys(Target t) throws Exception {
        open(t);

        var cairn = runCairn(MetricQuery.of(List.of("revenue", "line_qty"),
                List.of("regions.region_name")));
        var expected = runExpected(CompositeKeyFixture.EXPECTED_REVENUE_AND_QTY_BY_REGION);

        assertThat(SqlExecutor.diff(expected, cairn)).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("分治聚合的数字：华东营收 150 且明细 6，一个都不能多")
    void aggregateLocalityNumbers(Target t) throws Exception {
        open(t);

        var rows = runCairn(MetricQuery.of(List.of("revenue", "line_qty"),
                List.of("regions.region_name")));

        var east = rows.stream()
                .filter(r -> "华东".equals(String.valueOf(r.values().get(0))))
                .findFirst().orElseThrow(() -> new AssertionError("没有华东:" + rows));
        var numbers = east.values().stream()
                .filter(v -> v instanceof BigDecimal)
                .map(v -> ((BigDecimal) v).intValue())
                .toList();
        assertThat(numbers).contains(150, 6);
    }

    // ────────────────────────────────────────────────────────
    // 反证：漏一列会算出不同的数
    // ────────────────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("反证：只按 region_code 连会把 JP 的订单算进华东")
    void singleColumnJoinWouldBeWrong(Target t) throws Exception {
        open(t);

        // 夹具里有 ('E','CN')=华东 与 ('E','JP')=关东 —— 同编码不同国家。
        // 只连 region_code 的话，o4(E,JP,70) 会匹配到两条区域行，
        // 华东被算成 150 + 70 = 220，且结果行数翻倍。
        String sloppy = """
                SELECT r.region_name AS region_name, SUM(o.amount) AS revenue
                FROM fact_orders o
                JOIN dim_regions r ON o.region_code = r.region_code
                GROUP BY r.region_name
                """;
        var sloppyRows = runExpected(sloppy);
        var correctRows = runExpected(CompositeKeyFixture.EXPECTED_REVENUE_BY_REGION);

        assertThat(SqlExecutor.diff(correctRows, sloppyRows))
                .as("单列 join 必须与复合 join 得到不同结果 —— 否则这个测试证明不了任何事")
                .isNotEmpty();

        // 具体错法：华东多算 70
        var sloppyEast = sloppyRows.stream()
                .filter(r -> "华东".equals(String.valueOf(r.values().get(0))))
                .map(r -> (BigDecimal) r.values().get(1))
                .findFirst().orElseThrow();
        assertThat(sloppyEast)
                .as("漏掉 country_code 会把 o4(E,JP,70) 算进华东")
                .isEqualByComparingTo("220");
    }

    @Test
    @DisplayName("跨国家的同名编码：复合键与单列键会算出不同结果")
    void compositeKeyMattersWithCrossCountryData() throws Exception {
        // 这一条不依赖目标库：用规划器 + 生成 SQL 的结构断言就够。
        // 真正的数值证明需要改夹具数据，而那会让其它用例的期望值全部要改。
        // 折中：断言生成 SQL 里**确实**有两个连接条件。
        this.model = OssieLoader.load(new ByteArrayInputStream(
                CompositeKeyFixture.MODEL.getBytes(StandardCharsets.UTF_8)), "<composite>");

        var planned = (PlanningResult.Planned) Planner.plan(this.model,
                MetricQuery.of(List.of("revenue"), List.of("regions.region_name")));
        var sql = SqlRenderer.render(this.model,
                MetricQuery.of(List.of("revenue"), List.of("regions.region_name")),
                planned.plan(), com.liusongbo.cairn.spec.emit.SqlDialect.POSTGRESQL).sql();

        // 两个连接列必须都在、且以 AND 相连
        assertThat(sql).containsPattern("region_code\\W+=\\W+.*AND.*country_code");
        assertThat(sql).containsPattern("country_code\\W+=\\W+");
    }
}
