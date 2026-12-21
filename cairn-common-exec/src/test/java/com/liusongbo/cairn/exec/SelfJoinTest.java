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
 * 自关联的差分测试。
 *
 * <h2>为什么自关联特别容易错</h2>
 *
 * <p>同一张表在 SQL 里出现两次，必须用两个别名区分。
 * 别名用错的后果比一般 join 更隐蔽：
 *
 * <ul>
 *   <li>只用一个别名 → {@code ON d.parent_id = d.dept_id}，自比较，
 *       永远为空（或全匹配），结果行数要么 0 要么爆掉</li>
 *   <li>别名对调 → 把「父部门」当「子部门」算，数字看起来合理但算反了</li>
 * </ul>
 *
 * <p>两者都合法 SQL、都能执行、都不报错。
 */
@DisplayName("自关联差分测试")
class SelfJoinTest {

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
        t.schemaForSelfJoin().load(conn);
        this.model = OssieLoader.load(new ByteArrayInputStream(
                SelfJoinFixture.MODEL.getBytes(StandardCharsets.UTF_8)), "<selfjoin>");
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

    private String sqlOf(MetricQuery q) {
        var planned = (PlanningResult.Planned) Planner.plan(model, q);
        return SqlRenderer.render(model, q, planned.plan(), target.dialect()).sql();
    }

    private List<SqlExecutor.Row> runExpected(String sql) throws Exception {
        return SqlExecutor.query(conn, sql, List.of());
    }

    // ────────────────────────────────────────────────────────
    // 别名必须区分两侧
    // ────────────────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("同一张表出现两次，用两个不同别名")
    void twoDistinctAliases(Target t) throws Exception {
        open(t);

        var sql = sqlOf(MetricQuery.of(List.of("total_budget"),
                List.of("depts@dept_parent.to.name")));

        // 表出现两次
        long tableCount = java.util.regex.Pattern
                .compile("dim_depts").matcher(sql).results().count();
        assertThat(tableCount)
                .as("自关联要求 dim_depts 出现两次（FROM + JOIN），实际 SQL:" + sql)
                .isEqualTo(2);

        // 且两个别名不同 —— 关键。相同就别名失效，ON 条件变成自比较。
        assertThat(sql)
                .as("两个别名必须不同:" + sql)
                .containsPattern("FROM dim_depts \\S+\\s+JOIN dim_depts \\S+");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("ON 条件跨两个别名，不是自比较")
    void onConditionSpansBothAliases(Target t) throws Exception {
        open(t);

        var sql = sqlOf(MetricQuery.of(List.of("total_budget"),
                List.of("depts@dept_parent.to.name")));

        // 提取 ON 子句里的两侧限定符
        var m = java.util.regex.Pattern
                .compile("ON\\s+(\\S+)\\.\\S+\\s*=\\s*(\\S+)\\.\\S+")
                .matcher(sql);
        assertThat(m.find()).as("没找到 ON 条件:" + sql).isTrue();
        assertThat(m.group(1))
                .as("自关联的 ON 两侧必须是不同别名，否则是自比较")
                .isNotEqualTo(m.group(2));
    }

    // ────────────────────────────────────────────────────────
    // 数字
    // ────────────────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("按父部门汇总：与手写 self-join 一致")
    void budgetByParent(Target t) throws Exception {
        open(t);

        var cairn = runCairn(MetricQuery.of(List.of("total_budget"),
                List.of("depts@dept_parent.to.name")));
        var expected = runExpected(SelfJoinFixture.EXPECTED_BUDGET_BY_PARENT);

        assertThat(SqlExecutor.diff(expected, cairn)).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("数字：总部作父 70、技术体系作父 30")
    void budgetByParentNumbers(Target t) throws Exception {
        open(t);

        var rows = runCairn(MetricQuery.of(List.of("total_budget"),
                List.of("depts@dept_parent.to.name")));

        // 手算：总部是 d2(50) + d4(20) 的父 = 70；技术体系是 d3(30) 的父 = 30。
        // 研发部与华东分部没有子部门，不出现。
        assertThat(rows).hasSize(2);
        var byName = new java.util.HashMap<String, BigDecimal>();
        for (var r : rows) {
            byName.put(String.valueOf(r.values().get(0)), (BigDecimal) r.values().get(1));
        }
        assertThat(byName.get("总部")).isEqualByComparingTo("70");
        assertThat(byName.get("技术体系")).isEqualByComparingTo("30");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("反证：别名对调会把父算成子")
    void reversedAliasesWouldBeWrong(Target t) throws Exception {
        open(t);

        // 把 self-join 的两侧对调：按「子部门」分组、汇总「父部门」预算。
        // 结果应该是每个有父部门的子部门各拿到父的预算。
        String reversed = """
                SELECT child.name AS name, SUM(parent.budget) AS total_budget
                FROM dim_depts child
                JOIN dim_depts parent ON child.parent_id = parent.dept_id
                GROUP BY child.name
                """;
        var reversedRows = runExpected(reversed);
        var correctRows = runExpected(SelfJoinFixture.EXPECTED_BUDGET_BY_PARENT);

        assertThat(SqlExecutor.diff(correctRows, reversedRows))
                .as("两侧对调必须算出不同结果 —— 否则这个测试证明不了别名用对了")
                .isNotEmpty();
    }

    // ────────────────────────────────────────────────────────
    // 不用自关联的场景不该被强行 join
    // ────────────────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("按部门自己分组时不触发 self-join")
    void noSelfJoinWithoutRole(Target t) throws Exception {
        open(t);

        var sql = sqlOf(MetricQuery.of(List.of("total_budget"), List.of("depts.name")));

        long tableCount = java.util.regex.Pattern
                .compile("dim_depts").matcher(sql).results().count();
        assertThat(tableCount)
                .as("没有角色引用时不该自关联:" + sql)
                .isEqualTo(1);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("按部门自己分组的数字：每个部门各是各的")
    void budgetBySelfNumbers(Target t) throws Exception {
        open(t);

        var cairn = runCairn(MetricQuery.of(List.of("total_budget"), List.of("depts.name")));
        var expected = runExpected(SelfJoinFixture.EXPECTED_BUDGET_BY_SELF);

        assertThat(SqlExecutor.diff(expected, cairn)).isEmpty();

        // 手算：总部 100、技术体系 50、研发部 30、华东分部 20
        var byName = new java.util.HashMap<String, BigDecimal>();
        for (var r : cairn) {
            byName.put(String.valueOf(r.values().get(0)), (BigDecimal) r.values().get(1));
        }
        assertThat(byName.get("总部")).isEqualByComparingTo("100");
        assertThat(byName.get("研发部")).isEqualByComparingTo("30");
    }

    // ────────────────────────────────────────────────────────
    // 拒绝：缺基数的自关联
    // ────────────────────────────────────────────────────────

    @Test
    @DisplayName("缺基数的自关联仍要拒绝 —— 自关联不是放宽理由")
    void missingCardinalityStillRejected() throws Exception {
        this.model = OssieLoader.load(new ByteArrayInputStream(
                SelfJoinFixture.MODEL.getBytes(StandardCharsets.UTF_8)), "<selfjoin>");

        String noCardinality = SelfJoinFixture.MODEL.replace(
                "    cardinality: ManyToOne", "");
        var m2 = OssieLoader.load(new ByteArrayInputStream(
                noCardinality.getBytes(StandardCharsets.UTF_8)), "<nocard>");

        var result = Planner.plan(m2, MetricQuery.of(List.of("total_budget"),
                List.of("depts@dept_parent.to.name")));

        // 自关联本身不产生扇出风险（ManyToOne），但**缺基数**时仍无法证明，
        // 按 ADR-0003 应当拒绝。
        assertThat(result)
                .as("缺 cardinality 时必须拒绝，不能因为「自关联通常安全」就放过")
                .isInstanceOf(PlanningResult.Failure.class);
    }
}
