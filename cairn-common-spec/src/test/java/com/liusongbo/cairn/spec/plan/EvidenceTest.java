package com.liusongbo.cairn.spec.plan;

import com.liusongbo.cairn.spec.Cairn;
import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.auth.RowScope;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.ir.TimeGrain;
import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.Metric;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 数字的证据包。
 *
 * <h2>这组测试守的是什么</h2>
 *
 * <p>{@link Evidence} 的全部价值在于「每条 check 都是编译期真跑过的判定」。
 * 一句写死的「已校验无放大」也能让界面看起来很可信，而它是话术。
 *
 * <p>所以这里每条测试都做同一件事：**人为破坏那个条件，看对应的 check
 * 是不是真的变成 false**。这条纪律就是路线图 L3.2 的验收标准：
 *
 * <blockquote>
 * 人为制造一个不满足的条件，对应 check 必须消失或变成 false。
 * </blockquote>
 */
@DisplayName("数字的证据包")
class EvidenceTest {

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
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
                metrics:
                  - name: revenue
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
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
            """;

    private static SemanticModel model(String yaml) {
        try {
            return OssieLoader.load(new ByteArrayInputStream(
                    yaml.getBytes(StandardCharsets.UTF_8)), "<ev>");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Evidence evidenceOf(SemanticModel m, MetricQuery q) {
        var r = Cairn.compile(m, q, SqlDialect.POSTGRESQL, Policies.open(),
                Principal.anonymous());
        assertThat(r).as("这条查询应当编译通过：%s", r).isInstanceOf(CompileResult.Compiled.class);
        return ((CompileResult.Compiled) r).evidence();
    }

    private static Evidence evidence(String yaml, MetricQuery q) {
        return evidenceOf(model(yaml), q);
    }

    private static MetricQuery simple(String... metrics) {
        return new MetricQuery(List.of(metrics), List.of(), List.of(),
                TimeGrain.DAY, null);
    }

    private static Evidence.Check check(Evidence e, String name) {
        return e.checks().stream().filter(c -> c.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("没有这条判定：" + name
                        + "，实际有 " + e.checks().stream().map(Evidence.Check::name).toList()));
    }

    @Nested
    @DisplayName("证据必须是真判断，不是话术")
    class NotBoilerplate {

        @Test
        @DisplayName("单表查询：如实说「没有 join」，不是「已证明安全」")
        void singleTableSaysNoJoin() {
            var e = evidence(STAR, simple("revenue"));

            var joinSafe = check(e, "join_safe");
            assertThat(joinSafe.ok()).isTrue();
            assertThat(joinSafe.detail())
                    .as("单表没有 join 要说清是没有，而不是含糊地说安全")
                    .contains("没有事实表到维度的 join 边");
            assertThat(e.path().joins()).isEmpty();
        }

        @Test
        @DisplayName("跨表查询：依据是**逐条列出的边与基数**，不是一句结论")
        void crossTableListsActualEdges() {
            var e = evidence(STAR, new MetricQuery(List.of("revenue"),
                    List.of("customers.region"), List.of(), TimeGrain.DAY, null));

            var joinSafe = check(e, "join_safe");
            assertThat(joinSafe.ok()).isTrue();
            // 依据里要能看到真实的边与真实的方向
            assertThat(joinSafe.detail())
                    .contains("store_sales → customers")
                    .contains("MANY_TO_ONE");
            assertThat(e.path().joins()).hasSize(1);
        }

        @Test
        @DisplayName("放大行数的边：先被规划器拒掉，不会走到「出一个带证据的数字」")
        void expandingEdgeIsRejectedBeforeEvidence() {
            String oneToMany = STAR.replace(
                    "from_columns: [customer_id]\n    to_columns: [id]\n    cardinality: ManyToOne",
                    "from_columns: [customer_id]\n    to_columns: [id]\n    cardinality: OneToMany");

            var r = Cairn.compile(model(oneToMany), new MetricQuery(List.of("revenue"),
                            List.of("customers.region"), List.of(), TimeGrain.DAY, null),
                    SqlDialect.POSTGRESQL, Policies.open(), Principal.anonymous());

            assertThat(r).as("会放大行数的路径不该产出一个「有证据的正确数字」")
                    .isInstanceOf(CompileResult.Rejected.class);
            assertThat(((CompileResult.Rejected) r).primaryReason())
                    .isEqualTo(RejectionReason.UNSAFE_FANOUT);
        }

        @Test
        @DisplayName("证据里的 join_safe 依据来自真实计划的边 —— 计划里加一步它就会变")
        void joinSafeReflectsTheActualPlan() {
            var e = evidence(STAR, new MetricQuery(List.of("revenue"),
                    List.of("customers.region"), List.of(), TimeGrain.DAY, null));

            // 依据里列出的边必须与计划里的边一一对应
            var planned = e.path().joins();
            assertThat(planned).isNotEmpty();
            var joinSafe = check(e, "join_safe");
            for (var j : planned) {
                assertThat(joinSafe.detail())
                        .as("每条走过的边都要出现在依据里，否则这条 check 不是从计划来的")
                        .contains(j.from() + " → " + j.to() + "（" + j.cardinality() + "）");
            }
        }

        @Test
        @DisplayName("去掉基数声明 → no_unknown_cardinality 必须变 false 或查询被拒")
        void missingCardinalityIsVisible() {
            String noCard = STAR.replace("    cardinality: ManyToOne\n", "");

            CompileResult r;
            try {
                r = Cairn.compile(model(noCard), new MetricQuery(List.of("revenue"),
                        List.of("customers.region"), List.of(), TimeGrain.DAY, null),
                        SqlDialect.POSTGRESQL, Policies.open(), Principal.anonymous());
            } catch (IllegalArgumentException loadRejected) {
                // 加载期就拒了也满足要求：缺基数不会悄悄通过
                assertThat(loadRejected.getMessage()).isNotBlank();
                return;
            }
            assertThat(r).isInstanceOf(CompileResult.Rejected.class);
            assertThat(((CompileResult.Rejected) r).primaryReason())
                    .isEqualTo(RejectionReason.MISSING_CARDINALITY);
        }

        @Test
        @DisplayName("指标声明不可加 → additive 必须变 false")
        void nonAdditiveIsVisible() {
            // Ossie 没有可加性概念，Cairn 用扩展块声明
            String nonAdditive = STAR.replace(
                    "name: revenue\n        expression: {sql: SUM(amount)}\n        datatype: Decimal",
                    "name: revenue\n        expression: {sql: SUM(amount)}\n        datatype: Decimal\n"
                            + "        nonportable_extensions:\n"
                            + "          - vendor_name: cairn\n"
                            + "            data: {additive: false}");

            var e = evidence(nonAdditive, simple("revenue"));

            var additive = check(e, "additive");
            assertThat(additive.ok()).isFalse();
            assertThat(additive.detail()).contains("revenue");
        }

        @Test
        @DisplayName("不可加的说明必须点明「不能跨组相加或求平均」")
        void nonAdditiveExplainsCrossGroupLimit() {
            // 这句话曾经写成「单表查询不受影响」，而那是错的：
            // COUNT(DISTINCT tx_no) 按品类分组后各组相加，比真实票数高一截
            // （同一张小票被多个品类各计一次）。比率类指标相加更没有意义。
            //
            // 用户看到数字的同时必须知道它不能怎么用 —— 这条断言守的就是这个。
            String nonAdditive = STAR.replace(
                    "name: revenue\n        expression: {sql: SUM(amount)}\n        datatype: Decimal",
                    "name: revenue\n        expression: {sql: SUM(amount)}\n        datatype: Decimal\n"
                            + "        nonportable_extensions:\n"
                            + "          - vendor_name: cairn\n"
                            + "            data: {additive: false}");

            var e = evidence(nonAdditive, simple("revenue"));

            assertThat(check(e, "additive").detail())
                    .contains("不能跨组相加")
                    .contains("比率")
                    .doesNotContain("单表查询不受影响");
        }
    }

    @Nested
    @DisplayName("可加性：两个来源都要看")
    class Additivity {

        private static final String BASE = """
                version: "0.3.0.dev0"
                name: addi
                datasets:
                  - name: orders
                    source: dw.orders
                    primary_key: [id]
                    fields:
                      - name: id
                        expression: {sql: id}
                      - name: customer_id
                        expression: {sql: customer_id}
                      - name: amount
                        expression: {sql: amount}
                        datatype: Decimal
                    metrics:
                      - name: m
                        expression: {sql: SUM(amount)}
                        datatype: Decimal
                """;

        private MetricQuery q() {
            return simple("m");
        }

        @Test
        @DisplayName("表达式里有 COUNT DISTINCT → additive 变 false，即使声明了可加")
        void inferredNonAdditiveIsVisible() {
            // 声明里没写 additive（默认 true），但表达式本身不可加。
            // 编译器按「声明 ∧ 表达式」判；证据必须同口径，否则两处结论打架。
            String doc = BASE.replace("SUM(amount)", "COUNT(DISTINCT customer_id)");

            var e = evidence(doc, q());

            var additive = check(e, "additive");
            assertThat(additive.ok())
                    .as("表达式不可加，证据却说可加 —— 那比不给证据更糟")
                    .isFalse();
            assertThat(additive.detail()).contains("不可加函数");
        }

        @Test
        @DisplayName("声明里的不可加与表达式里的不可加要分别说清")
        void bothSourcesAreDistinguished() {
            String doc = BASE.replace(
                    "        datatype: Decimal\n",
                    "        datatype: Decimal\n"
                            + "        nonportable_extensions:\n"
                            + "          - vendor_name: cairn\n"
                            + "            data: {additive: false}\n");

            var e = evidence(doc, q());
            var additive = check(e, "additive");
            assertThat(additive.ok()).isFalse();
            assertThat(additive.detail()).contains("声明为不可加");
        }
    }

    @Nested
    @DisplayName("聚合层面")
    class AggregationFacts {

        @Test
        @DisplayName("单事实：说清「只有一个聚合单元」")
        void singleFact() {
            var e = evidence(STAR, simple("revenue"));
            var loc = check(e, "aggregate_locality");
            assertThat(loc.ok()).isTrue();
            assertThat(loc.detail()).contains("只有一个聚合单元");
            assertThat(e.aggregation().units()).isEqualTo(1);
        }

        @Test
        @DisplayName("编译无警告 → no_warnings 为真且说明没有警告")
        void noWarnings() {
            var e = evidence(STAR, simple("revenue"));
            var w = check(e, "no_warnings");
            assertThat(w.ok()).isTrue();
            assertThat(w.detail()).contains("没有留下警告");
        }
    }

    @Nested
    @DisplayName("层级展开必须披露读了哪张树")
    class HierarchyIsDisclosed {

        /** 带层级声明的星型模型：dept 树 + 一张事实表。 */
        private static final String TREE = """
                version: "0.3.0.dev0"
                name: tree
                datasets:
                  - name: depts
                    source: dw.depts
                    primary_key: [dept_id]
                    fields:
                      - name: dept_id
                        expression: {sql: dept_id}
                      - name: parent_id
                        expression: {sql: parent_id}
                  - name: costs
                    source: dw.costs
                    primary_key: [id]
                    fields:
                      - name: id
                        expression: {sql: id}
                      - name: dept_id
                        expression: {sql: dept_id}
                      - name: amount
                        expression: {sql: amount}
                        datatype: Decimal
                    metrics:
                      - name: total_cost
                        expression: {sql: SUM(amount)}
                        datatype: Decimal
                relationships:
                  - name: cost_dept
                    from: costs
                    to: depts
                    from_columns: [dept_id]
                    to_columns: [dept_id]
                    cardinality: ManyToOne
                  - name: dept_parent
                    from: depts
                    to: depts
                    from_columns: [parent_id]
                    to_columns: [dept_id]
                    cardinality: ManyToOne
                    nonportable_extensions:
                      - vendor_name: cairn
                        data: {hierarchy: Dept}
                """;

        private MetricQuery subtree() {
            return new MetricQuery(List.of("total_cost"), List.of(),
                    List.of(new Filter("costs.dept_id", Filter.Operator.IN_SUBTREE,
                            new Filter.Value.Hierarchy("Dept", Filter.Value.text("d2")))),
                    TimeGrain.DAY, null);
        }

        @Test
        @DisplayName("递归展开：说清概念、方向、起点与读的树表")
        void recursionIsDisclosed() {
            var e = evidence(TREE, subtree());

            assertThat(e.hierarchies())
                    .as("层级展开读了另一张表却不说，用户会以为只读了一张表")
                    .hasSize(1);
            var h = e.hierarchies().get(0);
            assertThat(h.concept()).isEqualTo("Dept");
            assertThat(h.direction()).isEqualTo("SUBTREE");
            assertThat(h.seed()).isEqualTo("'d2'");
            assertThat(h.source())
                    .as("递归时读的是节点表的**物理来源**，不是 dataset 名")
                    .isEqualTo("dw.depts");
            assertThat(h.viaClosure()).isFalse();
        }

        @Test
        @DisplayName("走闭包表时，披露的是**那张闭包表**，不是节点表")
        void closureIsDisclosedAsItsOwnTable() {
            String withClosure = TREE.replace("data: {hierarchy: Dept}",
                    "data: {hierarchy: Dept, closure: dw.dept_closure}");

            var e = evidence(withClosure, subtree());

            var h = e.hierarchies().get(0);
            assertThat(h.viaClosure()).isTrue();
            assertThat(h.source())
                    .as("读的是闭包表，说成节点表会让人去核对错的表")
                    .isEqualTo("dw.dept_closure");
        }

        @Test
        @DisplayName("没有层级筛选时不披露 —— 空列表就是「没有」，不是「不知道」")
        void noHierarchyNoDisclosure() {
            var e = evidence(TREE, simple("total_cost"));
            assertThat(e.hierarchies()).isEmpty();
        }

        @Test
        @DisplayName("没有跨表 join 时，join_safe 的措辞不能暗示「只读了一张表」")
        void joinSafeWordingIsPrecise() {
            var e = evidence(TREE, subtree());
            var joinSafe = check(e, "join_safe");
            assertThat(joinSafe.ok()).isTrue();
            assertThat(joinSafe.detail())
                    .as("joins 只覆盖事实表到维度那一段，措辞不能说成「没有跨表」")
                    .contains("事实表到维度")
                    .doesNotContain("查询没有跨表 join");
        }
    }

    @Nested
    @DisplayName("权限必须出现在证据里")
    class ScopeIsVisible {

        @Test
        @DisplayName("行级收窄要能看见 —— 否则用户以为拿到的是全量")
        void restrictedRowsAreDisclosed() {
            AccessPolicy scoped = new AccessPolicy() {
                @Override
                public Verdict canUseMetric(Principal p, SemanticModel m, Metric metric) {
                    return Verdict.ALLOW;
                }

                @Override
                public Verdict canUseDataset(Principal p, SemanticModel m, Dataset d) {
                    return Verdict.ALLOW;
                }

                @Override
                public RowScope rowScope(Principal p, SemanticModel m, Dataset d) {
                    if (d.name().equals("store_sales")) {
                        return new RowScope.Restricted(List.of(new Filter(
                                "store_sales.customer_id", Filter.Operator.EQ,
                                Filter.Value.text("c1"))));
                    }
                    return new RowScope.Unrestricted();
                }
            };

            var r = Cairn.compile(model(STAR), simple("revenue"),
                    SqlDialect.POSTGRESQL, scoped, Principal.anonymous());
            assertThat(r).isInstanceOf(CompileResult.Compiled.class);
            var e = ((CompileResult.Compiled) r).evidence();

            assertThat(e.rowScopes())
                    .as("收窄必须出现在证据里，不能只存在于策略配置里")
                    .anySatisfy(n -> {
                        assertThat(n.dataset()).isEqualTo("store_sales");
                        assertThat(n.limited()).isTrue();
                        assertThat(n.filters()).anySatisfy(f ->
                                assertThat(f).contains("customer_id"));
                    });
        }

        @Test
        @DisplayName("不受限时明说 limited=false，不把它藏起来")
        void unrestrictedIsStated() {
            var e = evidence(STAR, simple("revenue"));

            assertThat(e.rowScopes()).isNotEmpty();
            assertThat(e.rowScopes()).allSatisfy(n ->
                    assertThat(n.limited()).isFalse());
        }

        @Test
        @DisplayName("权限事实不算「正确性不成立」")
        void scopeChecksDoNotFailCorrectness() {
            var e = evidence(STAR, simple("revenue"));
            assertThat(e.checks())
                    .allSatisfy(c -> assertThat(c.kind())
                            .isEqualTo(Evidence.Check.Kind.CORRECTNESS));
        }
    }

    @Nested
    @DisplayName("证据自身的约束")
    class ShapeGuards {

        @Test
        @DisplayName("没有依据的判定不允许存在 —— 只有结论的证据不是证据")
        void checkNeedsDetail() {
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                            new Evidence.Check("join_safe", true, "  ", null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("依据");
        }

        @Test
        @DisplayName("匿名判定不允许存在 —— 没法核对")
        void checkNeedsName() {
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                            new Evidence.Check("", true, "无", null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("名字");
        }

        @Test
        @DisplayName("evidence 出现在编译产物里，也可以被老构造器留空")
        void evidenceIsOptionalOnLegacyConstructor() {
            var legacy = new CompileResult.Compiled("SELECT 1", null, List.of());
            assertThat(legacy.evidence()).isNull();
        }
    }
}
