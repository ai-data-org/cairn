package com.liusongbo.cairn.exec;

import com.liusongbo.cairn.spec.Cairn;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.emit.SqlRenderer;
import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.ir.TimeGrain;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import com.liusongbo.cairn.spec.plan.CompileResult;
import com.liusongbo.cairn.spec.plan.PlanningResult;
import com.liusongbo.cairn.spec.plan.Planner;
import com.liusongbo.cairn.spec.plan.RejectionReason;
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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 层级筛选的差分测试：Cairn 生成的递归 CTE 与手写递归 SQL 比结果。
 *
 * <h2>为什么这组必须真跑</h2>
 *
 * <p>层级展开的正确性没法靠「SQL 里有没有 WITH RECURSIVE」证明。
 * 它能用十几种方式写错而依然语法正确：锚点方向反了、递归项用了 key 而不是
 * parent、UNION 写成 UNION ALL（环上死循环）、表别名指错一侧……
 * 每一种都返回**一个数字**，只有跟手写 SQL 对照才知道对不对。
 *
 * <p>数据里刻意留了一个自环节点 {@code sz}：它是「靠 UNION 去重来终止」
 * 这个性质的唯一证据。用 UNION ALL 的实现在这里会挂或超时。
 */
@DisplayName("层级筛选差分测试")
class HierarchyDifferentialTest {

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
        // 层级夹具单独装：它不属于任何现有夹具，塞进别人的建表脚本里
        // 会让那些测试的「数据形状」变得难以解释
        if (t.dialect() == SqlDialect.DORIS) {
            HierarchyFixture.createSchemaForDoris(conn);
        } else {
            HierarchyFixture.createSchema(conn);
        }
        this.model = OssieLoader.load(new ByteArrayInputStream(
                HierarchyFixture.MODEL.getBytes(StandardCharsets.UTF_8)), "<hierarchy>");
    }

    @AfterEach
    void close() throws Exception {
        if (conn != null && !conn.isClosed()) {
            conn.close();
        }
    }

    private List<SqlExecutor.Row> runCairn(Filter filter) throws Exception {
        var q = new MetricQuery(List.of("total_cost"), List.of(), List.of(filter),
                TimeGrain.DAY, null);
        var planned = Planner.plan(model, q);
        if (!(planned instanceof PlanningResult.Planned p)) {
            throw new AssertionError("预期规划成功，却被拒绝："
                    + ((PlanningResult.Failure) planned).diagnostics());
        }
        var sql = SqlRenderer.render(model, q, p.plan(), target.dialect());
        return SqlExecutor.query(conn, sql);
    }

    private List<SqlExecutor.Row> runExpected(String sql) throws Exception {
        return SqlExecutor.query(conn, sql, List.of());
    }

    private static Filter subtree(String seed) {
        return new Filter("costs.dept_id", Filter.Operator.IN_SUBTREE,
                new Filter.Value.Hierarchy("Dept", Filter.Value.text(seed)));
    }

    private static Filter ancestors(String seed) {
        return new Filter("costs.dept_id", Filter.Operator.IN_ANCESTORS,
                new Filter.Value.Hierarchy("Dept", Filter.Value.text(seed)));
    }

    /** 单个标量结果。 */
    private static BigDecimal amount(List<SqlExecutor.Row> rows) {
        assertThat(rows).hasSize(1);
        return (BigDecimal) rows.get(0).values().get(0);
    }

    // ────────────────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("d2 子树：与手写递归 SQL 一致（90）")
    void subtreeMatchesHandwritten(Target t) throws Exception {
        open(t);
        assumeTrue(t.dialect().supportsRecursiveCte(),
                "「" + t.label() + "」不支持递归 CTE，由拒绝用例覆盖");

        var cairn = runCairn(subtree("d2"));
        var expected = runExpected(HierarchyFixture.EXPECTED_SUBTREE_D2);

        assertThat(SqlExecutor.diff(expected, cairn)).isEmpty();
        assertThat(amount(cairn)).isEqualByComparingTo("90");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("d5 祖先链：往上的方向与手写 SQL 一致（190）")
    void ancestorsMatchesHandwritten(Target t) throws Exception {
        open(t);
        assumeTrue(t.dialect().supportsRecursiveCte(),
                "「" + t.label() + "」不支持递归 CTE，由拒绝用例覆盖");

        var cairn = runCairn(ancestors("d5"));
        var expected = runExpected(HierarchyFixture.EXPECTED_ANCESTORS_D5);

        assertThat(SqlExecutor.diff(expected, cairn)).isEmpty();
        assertThat(amount(cairn)).isEqualByComparingTo("190");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("自环节点上递归能终止，且不重复计数")
    void selfLoopTerminates(Target t) throws Exception {
        open(t);
        assumeTrue(t.dialect().supportsRecursiveCte(),
                "「" + t.label() + "」不支持递归 CTE，由拒绝用例覆盖");

        var cairn = runCairn(subtree("sz"));

        // sz 没有成本 —— 结果是一个 NULL 的 SUM，不是「卡住」也不是空行集
        assertThat(cairn).hasSize(1);
        assertThat(cairn.get(0).values().get(0)).isNull();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("叶子节点的子树只含自己 —— 不是空集")
    void leafSubtreeIncludesItself(Target t) throws Exception {
        open(t);
        assumeTrue(t.dialect().supportsRecursiveCte(),
                "「" + t.label() + "」不支持递归 CTE，由拒绝用例覆盖");

        var cairn = runCairn(subtree("d5"));

        // 不含自己会返回 NULL。而「这个部门下面没有数据」与
        // 「这个部门自己花了 10」是两个结论 —— 前者会让人以为部门没花钱
        assertThat(amount(cairn)).isEqualByComparingTo("10");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("整棵 d1 树：与手写 SQL 一致（210）")
    void fullTreeMatches(Target t) throws Exception {
        open(t);
        assumeTrue(t.dialect().supportsRecursiveCte(),
                "「" + t.label() + "」不支持递归 CTE，由拒绝用例覆盖");

        var cairn = runCairn(subtree("d1"));
        var expected = runExpected(HierarchyFixture.EXPECTED_SUBTREE_D1);

        assertThat(SqlExecutor.diff(expected, cairn)).isEmpty();
        assertThat(amount(cairn)).isEqualByComparingTo("210");
    }

    /**
     * 对照：手写 SQL 若用 {@code UNION ALL}，在自环节点上会一直递归。
     *
     * <p>这条断言证明「必须用 UNION」不是教条 —— 它是可测的。
     * 用 {@code SET SESSION cte_max_recursion_depth} 把它压到很小的值，
     * 让它快速失败而不是等一分钟。MySQL 报 3636；PG 会一直跑到内存耗尽，
     * 所以只在 MySQL 上跑（PG 的行为由 {@link #selfLoopTerminates} 从正面覆盖）。
     */
    @Test
    @DisplayName("UNION ALL 在自环上不会终止 —— 证明去重是必需的，不是风格")
    void unionAllDoesNotTerminate() throws Exception {
        var t = Target.mysql();
        assumeTrue(t.available(), "MySQL 不可用");
        open(t);
        try (var st = conn.createStatement()) {
            st.execute("SET SESSION cte_max_recursion_depth = 50");
        }
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> runExpected("""
                WITH RECURSIVE bad(k) AS (
                  SELECT dept_id FROM dim_depts_tree WHERE dept_id = 'sz'
                  UNION ALL
                  SELECT c.dept_id FROM dim_depts_tree c JOIN bad ON c.parent_id = bad.k
                )
                SELECT COUNT(*) FROM bad
                """))
                .isInstanceOf(java.sql.SQLException.class)
                // 断言文案而不是错误码 3636：驱动会把它翻译成这句人话，
                // 而错误码在不同的 MySQL 版本/方言包装里不一定原样保留
                .hasMessageContaining("Recursive query aborted");
        try (var st = conn.createStatement()) {
            st.execute("SET SESSION cte_max_recursion_depth = DEFAULT");
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("Doris：编译期就拒绝，而不是让库报语法错")
    void dorisIsRejectedAtCompileTime(Target t) throws Exception {
        assumeTrue(t.dialect() == SqlDialect.DORIS, "只对不支持递归的方言有意义");
        open(t);

        var q = new MetricQuery(List.of("total_cost"), List.of(), List.of(subtree("d2")),
                TimeGrain.DAY, null);
        var r = Cairn.compile(model, q, t.dialect(), Policies.open(), Principal.anonymous());

        assertThat(r).isInstanceOf(CompileResult.Rejected.class);
        assertThat(((CompileResult.Rejected) r).primaryReason())
                .isEqualTo(RejectionReason.RECURSION_UNSUPPORTED);
    }

    // ────────────────────────────────────────────────────────
    // 闭包表：递归的替代路径
    // ────────────────────────────────────────────────────────

    /**
     * 同一份模型换成「层级边声明了闭包表」的版本。
     *
     * <p>**不换夹具数据** —— 闭包表与部门树在同一份数据上并存，
     * 于是两边算出来的必须是同一个数。这是这组测试的全部意义。
     */
    private void openWithClosure(Target t) throws Exception {
        open(t);
        this.model = OssieLoader.load(new ByteArrayInputStream(
                HierarchyFixture.MODEL_WITH_CLOSURE.getBytes(StandardCharsets.UTF_8)),
                "<hierarchy-closure>");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("闭包表与递归算出的子树是同一个数（90）")
    void closureMatchesRecursion(Target t) throws Exception {
        openWithClosure(t);
        assumeTrue(t.dialect().supportsRecursiveCte(),
                "「" + t.label() + "」不支持递归，没有可对照的递归结果");

        var viaClosure = runCairn(subtree("d2"));
        // 换成没有闭包表的模型跑同一条查询
        open(t);
        var viaRecursion = runCairn(subtree("d2"));

        assertThat(SqlExecutor.diff(viaRecursion, viaClosure))
                .as("闭包表与递归必须给出完全相同的结果 —— 它们回答的是同一个问题")
                .isEmpty();
        assertThat(amount(viaClosure)).isEqualByComparingTo("90");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("祖先链：闭包表与递归一致（190）")
    void closureAncestorsMatchRecursion(Target t) throws Exception {
        openWithClosure(t);
        assumeTrue(t.dialect().supportsRecursiveCte(),
                "「" + t.label() + "」不支持递归，没有可对照的递归结果");

        var viaClosure = runCairn(ancestors("d5"));
        open(t);
        var viaRecursion = runCairn(ancestors("d5"));

        assertThat(SqlExecutor.diff(viaRecursion, viaClosure)).isEmpty();
        assertThat(amount(viaClosure)).isEqualByComparingTo("190");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("闭包表路径不生成递归 CTE —— 任何方言都能跑")
    void closureDoesNotUseRecursion(Target t) throws Exception {
        openWithClosure(t);
        var sql = compileSql(subtree("d2"), t.dialect());

        assertThat(sql).doesNotContain("WITH RECURSIVE");
        assertThat(sql).contains("dept_closure");
        // 子树方向：锚定祖先列、取后代列。
        // 用方言自己的引号 —— MySQL 是反引号，写死双引号会在那边恒假。
        assertThat(sql).contains(t.dialect().quote("ancestor") + " = ?");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("祖先方向把两列对调 —— 用同一列会得到相反方向的叶子集")
    void closureAncestorsSwapColumns(Target t) throws Exception {
        openWithClosure(t);
        String sql = compileSql(ancestors("d5"), t.dialect());

        assertThat(sql).contains(t.dialect().quote("descendant") + " = ?");
        assertThat(sql).doesNotContain(t.dialect().quote("ancestor") + " = ?");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("叶子节点在闭包表上也是「只含自己」 —— 自反行不能少")
    void closureLeafIncludesItself(Target t) throws Exception {
        openWithClosure(t);
        var cairn = runCairn(subtree("d5"));
        assertThat(amount(cairn)).isEqualByComparingTo("10");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("闭包表在 Doris 上能跑 —— 这正是它存在的理由")
    void closureWorksOnNonRecursiveDialect(Target t) throws Exception {
        assumeTrue(!t.dialect().supportsRecursiveCte(),
                "只对不支持递归的方言有意义");
        openWithClosure(t);

        var cairn = runCairn(subtree("d2"));
        assertThat(amount(cairn)).isEqualByComparingTo("90");
    }

    /** 只编译，不执行。 */
    private String compileSql(Filter filter, SqlDialect dialect) {
        var q = new MetricQuery(List.of("total_cost"), List.of(), List.of(filter),
                TimeGrain.DAY, null);
        var planned = Planner.plan(model, q);
        if (!(planned instanceof PlanningResult.Planned p)) {
            throw new AssertionError("预期规划成功，却被拒绝："
                    + ((PlanningResult.Failure) planned).diagnostics());
        }
        return SqlRenderer.render(model, q, p.plan(), dialect).sql();
    }
}
