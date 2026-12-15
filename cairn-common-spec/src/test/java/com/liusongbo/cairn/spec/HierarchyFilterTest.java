package com.liusongbo.cairn.spec;

import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.auth.RowScope;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.ir.TimeGrain;
import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.Field;
import com.liusongbo.cairn.spec.model.Metric;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.plan.CompileResult;
import com.liusongbo.cairn.spec.plan.RejectionReason;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 层级筛选：{@code IN_SUBTREE} / {@code IN_ANCESTORS}。
 *
 * <h2>这组测试在防什么</h2>
 *
 * <p>层级筛选最危险的失败方式不是崩溃，是**悄悄只筛了种子自己**：
 * SQL 合法、跑得通、返回一个偏小的数字，而用户以为拿到了整棵子树。
 * 所以这里的每一条都在断言「该展开的真的展开了」或「展不开时明确拒绝了」。
 */
@DisplayName("层级筛选")
class HierarchyFilterTest {

    /** 成本表 + 部门树。两个 dataset 才看得出「层级走的是哪张表」。 */
    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: hierarchy_model
            datasets:
              - name: depts
                source: dw.dim_depts
                primary_key: [dept_id]
                fields:
                  - name: dept_id
                    expression: {sql: dept_id}
                    datatype: String
                  - name: parent_id
                    expression: {sql: parent_id}
                    datatype: String
                  - name: name
                    expression: {sql: name}
                    datatype: String
              - name: costs
                source: dw.fact_costs
                primary_key: [id]
                fields:
                  - name: id
                    expression: {sql: id}
                    datatype: Integer
                  - name: dept_id
                    expression: {sql: dept_id}
                    datatype: String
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

    private static SemanticModel model() {
        try {
            return loadModel();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static SemanticModel loadModel() throws java.io.IOException {
        return com.liusongbo.cairn.spec.ossie.OssieLoader.load(
                new java.io.ByteArrayInputStream(
                        MODEL.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                "<hierarchy-fixture>");
    }

    private static CompileResult compile(Filter filter, SqlDialect dialect) {
        return Cairn.compile(model(),
                new MetricQuery(List.of("total_cost"), List.of(), List.of(filter), TimeGrain.DAY, null),
                dialect, Policies.open(), Principal.anonymous());
    }

    private static Filter subtree(Filter.Value seed) {
        return new Filter("costs.dept_id", Filter.Operator.IN_SUBTREE,
                new Filter.Value.Hierarchy("Dept", seed));
    }

    @Nested
    @DisplayName("展开成递归 CTE")
    class Rendering {

        @Test
        @DisplayName("子树：锚点是种子自己，递归项按父子列往下走")
        void subtreeRendersRecursiveCte() {
            var r = compile(subtree(Filter.Value.text("d2")), SqlDialect.POSTGRESQL);
            assertThat(r).isInstanceOf(CompileResult.Compiled.class);
            String sql = ((CompileResult.Compiled) r).sql();

            assertThat(sql).contains("WITH RECURSIVE");
            assertThat(sql).contains("\"cairn_n\".\"dept_id\" = ?");
            // 递归项必须是「子.父列 = 上轮.标识列」
            assertThat(sql).contains("\"cairn_c\".\"parent_id\" = \"cairn_t\".\"cairn_key\"");
            // 去重键：没有 UNION 就没有终止保证
            assertThat(sql).contains(" UNION ");
            assertThat(sql).doesNotContain("UNION ALL");
            // 外层字段与树里的标识列比较
            assertThat(sql).contains("\"t1\".\"dept_id\" IN (WITH RECURSIVE");
        }

        @Test
        @DisplayName("祖先链：递归项按「父的标识列 = 上轮的父指针」往上走，并带上父指针")
        void ancestorsRendersUpwardRecursion() {
            var r = compile(new Filter("costs.dept_id", Filter.Operator.IN_ANCESTORS,
                    new Filter.Value.Hierarchy("Dept", Filter.Value.text("d5"))),
                    SqlDialect.MYSQL);
            assertThat(r).isInstanceOf(CompileResult.Compiled.class);
            String sql = ((CompileResult.Compiled) r).sql();

            assertThat(sql).contains("`cairn_key`, `cairn_up`");
            assertThat(sql).contains("`cairn_p`.`dept_id` = `cairn_t`.`cairn_up`");
            assertThat(sql).doesNotContain("UNION ALL");
        }

        @Test
        @DisplayName("种子值走参数绑定，不拼进 SQL")
        void seedIsParameterised() {
            var c = (CompileResult.Compiled) compile(subtree(Filter.Value.text("d2' OR 1=1")),
                    SqlDialect.POSTGRESQL);
            assertThat(c.sql()).doesNotContain("OR 1=1");
            assertThat(c.params()).containsExactly("d2' OR 1=1");
        }

        @Test
        @DisplayName("同一段 SQL 里两个层级筛选不会撞 CTE 名字")
        void twoHierarchiesGetDistinctNames() {
            var q = new MetricQuery(List.of("total_cost"), List.of(),
                    List.of(subtree(Filter.Value.text("d2")),
                            new Filter("costs.dept_id", Filter.Operator.IN_ANCESTORS,
                                    new Filter.Value.Hierarchy("Dept", Filter.Value.text("d5")))),
                    TimeGrain.DAY, null);
            var r = Cairn.compile(model(), q, SqlDialect.POSTGRESQL, Policies.open(),
                    Principal.anonymous());
            String sql = ((CompileResult.Compiled) r).sql();
            assertThat(sql).contains("\"cairn_tree_0\"");
            assertThat(sql).contains("\"cairn_tree_1\"");
        }

        @Test
        @DisplayName("表来源按段加引号 —— dw.dim_depts 不能整段包成一个名字")
        void qualifiedSourceIsQuotedPerSegment() {
            String sql = ((CompileResult.Compiled) compile(subtree(Filter.Value.text("d2")),
                    SqlDialect.POSTGRESQL)).sql();
            assertThat(sql).contains("\"dw\".\"dim_depts\"");
            assertThat(sql).doesNotContain("\"dw.dim_depts\"");
        }
    }

    /**
     * 声明了闭包表的模型：同样的层级筛选，编译成一次普通子查询。
     *
     * <p>闭包表路径最容易错的地方是**列对调** —— 子树要按祖先列过滤、
     * 取出后代列；祖先方向正好相反。对调错了 SQL 依然合法，只是答案反过来，
     * 也就是「筛选的是一棵倒过来的树」。所以每个方向都单独断言列名。
     */
    @Nested
    @DisplayName("闭包表：不生成递归，退化成一次子查询")
    class ClosureRendering {

        private static final String CLOSURE_MODEL = MODEL.replace(
                "data: {hierarchy: Dept}",
                String.join("\n", java.util.List.of(
                        "data:",
                        "                      hierarchy: Dept",
                        "                      closure:",
                        "                        table: dw.dept_closure",
                        "                        ancestor: anc",
                        "                        descendant: desc_")));

        private static CompileResult compileClosure(Filter filter, SqlDialect dialect) {
            try {
                var m = com.liusongbo.cairn.spec.ossie.OssieLoader.load(
                        new java.io.ByteArrayInputStream(
                                CLOSURE_MODEL.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                        "<closure>");
                return Cairn.compile(m,
                        new MetricQuery(java.util.List.of("total_cost"), java.util.List.of(),
                                java.util.List.of(filter), TimeGrain.DAY, null),
                        dialect, Policies.open(), Principal.anonymous());
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }

        @Test
        @DisplayName("子树：按祖先列过滤、取后代列")
        void subtreeReadsDescendant() {
            var c = (CompileResult.Compiled) compileClosure(subtree(Filter.Value.text("d2")),
                    SqlDialect.POSTGRESQL);
            assertThat(c.sql()).doesNotContain("WITH RECURSIVE");
            assertThat(c.sql()).contains("SELECT \"desc_\" FROM \"dw\".\"dept_closure\""
                    + " WHERE \"anc\" = ?");
            assertThat(c.params()).containsExactly("d2");
        }

        @Test
        @DisplayName("祖先方向：列正好对调")
        void ancestorsSwapsColumns() {
            var c = (CompileResult.Compiled) compileClosure(
                    new Filter("costs.dept_id", Filter.Operator.IN_ANCESTORS,
                            new Filter.Value.Hierarchy("Dept", Filter.Value.text("d5"))),
                    SqlDialect.POSTGRESQL);
            assertThat(c.sql()).contains("SELECT \"anc\" FROM \"dw\".\"dept_closure\""
                    + " WHERE \"desc_\" = ?");
            assertThat(c.sql()).doesNotContain("WITH RECURSIVE");
        }

        @Test
        @DisplayName("Doris 上闭包表能跑 —— 这正是它存在的理由")
        void dorisWorksThroughClosure() {
            var r = compileClosure(subtree(Filter.Value.text("d2")), SqlDialect.DORIS);
            assertThat(r).isInstanceOf(CompileResult.Compiled.class);
            assertThat(((CompileResult.Compiled) r).sql()).contains("`dept_closure`");
        }

        @Test
        @DisplayName("闭包表优先于递归 —— 即使方言支持递归也不用")
        void closureWinsOverRecursion() {
            var c = (CompileResult.Compiled) compileClosure(subtree(Filter.Value.text("d2")),
                    SqlDialect.MYSQL);
            assertThat(c.sql()).contains("dept_closure");
            assertThat(c.sql()).doesNotContain("RECURSIVE");
        }
    }

    @Nested
    @DisplayName("明确拒绝，而不是悄悄只筛一个值")
    class Rejections {

        @Test
        @DisplayName("Doris：不支持递归 CTE —— 说清楚是库的问题，不是查询的问题")
        void dorisRejectsRecursion() {
            var r = compile(subtree(Filter.Value.text("d2")), SqlDialect.DORIS);
            assertThat(r).isInstanceOf(CompileResult.Rejected.class);
            var d = ((CompileResult.Rejected) r).primaryReason();
            assertThat(d).isEqualTo(RejectionReason.RECURSION_UNSUPPORTED);
            assertThat(d.fixableBy()).isEqualTo(RejectionReason.FixableBy.ADMIN);
            String msg = ((CompileResult.Rejected) r).diagnostics().get(0).message();
            assertThat(msg).contains("doris").contains("不支持递归");
        }

        @Test
        @DisplayName("概念没有层级声明 —— 拒绝，并说明「不能退化成只匹配这一个值」")
        void unboundConceptRejects() {
            var r = compile(new Filter("costs.dept_id", Filter.Operator.IN_SUBTREE,
                    new Filter.Value.Hierarchy("Region", Filter.Value.text("d2"))),
                    SqlDialect.POSTGRESQL);
            assertThat(r).isInstanceOf(CompileResult.Rejected.class);
            var rejected = (CompileResult.Rejected) r;
            assertThat(rejected.primaryReason()).isEqualTo(RejectionReason.HIERARCHY_UNBOUND);
            assertThat(rejected.diagnostics().get(0).message())
                    .contains("Region")
                    .contains("只筛一个值");
        }

        @Test
        @DisplayName("起点类型与标识列不符 —— 拒绝（库里会隐式转换，结果是空集）")
        void typeMismatchRejects() {
            var r = compile(subtree(Filter.Value.number(42)), SqlDialect.POSTGRESQL);
            assertThat(r).isInstanceOf(CompileResult.Rejected.class);
            assertThat(((CompileResult.Rejected) r).primaryReason())
                    .isEqualTo(RejectionReason.HIERARCHY_UNBOUND);
            assertThat(((CompileResult.Rejected) r).diagnostics().get(0).message())
                    .contains("类型不匹配");
        }

        @Test
        @DisplayName("算子与值不成对 —— 构造时就拒，不让它流到渲染器")
        void operatorValueMustPair() {
            assertThatThrownBy(() -> new Filter("costs.dept_id", Filter.Operator.IN_SUBTREE,
                    Filter.Value.text("d2")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("层级值");
            assertThatThrownBy(() -> new Filter("costs.dept_id", Filter.Operator.IN,
                    new Filter.Value.Hierarchy("Dept", Filter.Value.text("d2"))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("IN_SUBTREE");
        }

        @Test
        @DisplayName("层级起点不能是列表 —— 一棵子树不能有多个根")
        void seedMustBeScalar() {
            assertThatThrownBy(() -> new Filter.Value.Hierarchy("Dept",
                    new Filter.Value.List(List.of(Filter.Value.text("a"), Filter.Value.text("b")))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("一个具体值");
        }
    }

    @Nested
    @DisplayName("模型加载期的约束")
    class ModelValidation {

        private static SemanticModel load(String relationships) {
            try {
                return loadUnchecked(relationships);
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }

        private static SemanticModel loadUnchecked(String relationships) throws java.io.IOException {
            String doc = """
                    version: "0.3.0.dev0"
                    name: bad
                    datasets:
                      - name: depts
                        source: dw.dim_depts
                        primary_key: [dept_id]
                        fields:
                          - name: dept_id
                            expression: {sql: dept_id}
                          - name: parent_id
                            expression: {sql: parent_id}
                    relationships:
                    """ + relationships;
            return com.liusongbo.cairn.spec.ossie.OssieLoader.load(
                    new java.io.ByteArrayInputStream(
                            doc.getBytes(java.nio.charset.StandardCharsets.UTF_8)), "<bad>");
        }

        @Test
        @DisplayName("同一概念两条层级边 —— 加载即拒（任选一条会让结果取决于声明顺序）")
        void twoHierarchiesOnOneConcept() {
            assertThatThrownBy(() -> load("""
                      - name: a
                        from: depts
                        to: depts
                        from_columns: [parent_id]
                        to_columns: [dept_id]
                        cardinality: ManyToOne
                        nonportable_extensions:
                          - vendor_name: cairn
                            data: {hierarchy: Dept}
                      - name: b
                        from: depts
                        to: depts
                        from_columns: [parent_id]
                        to_columns: [dept_id]
                        cardinality: ManyToOne
                        nonportable_extensions:
                          - vendor_name: cairn
                            data: {hierarchy: Dept}
                    """))
                    .hasMessageContaining("两条层级关系");
        }

        @Test
        @DisplayName("层级边必须是自关联")
        void hierarchyMustBeSelfJoin() {
            String doc = """
                    version: "0.3.0.dev0"
                    name: bad
                    datasets:
                      - name: depts
                        source: dw.dim_depts
                        primary_key: [dept_id]
                        fields:
                          - name: dept_id
                            expression: {sql: dept_id}
                          - name: parent_id
                            expression: {sql: parent_id}
                      - name: other
                        source: dw.other
                        fields:
                          - name: x
                            expression: {sql: x}
                    relationships:
                      - name: h
                        from: depts
                        to: other
                        from_columns: [parent_id]
                        to_columns: [x]
                        cardinality: ManyToOne
                        nonportable_extensions:
                          - vendor_name: cairn
                            data: {hierarchy: Dept}
                    """;
            assertThatThrownBy(() -> com.liusongbo.cairn.spec.ossie.OssieLoader.load(
                    new java.io.ByteArrayInputStream(
                            doc.getBytes(java.nio.charset.StandardCharsets.UTF_8)), "<bad>"))
                    .hasMessageContaining("自关联");
        }

        @Test
        @DisplayName("普通关系不受影响 —— 没有声明就是没有，不是错误")
        void plainRelationshipsUnaffected() {
            SemanticModel m = load("""
                      - name: plain
                        from: depts
                        to: depts
                        from_columns: [parent_id]
                        to_columns: [dept_id]
                        cardinality: ManyToOne
                    """);
            assertThat(m.hierarchyOf("Dept")).isNull();
            assertThat(m.relationships()).hasSize(1);
        }

        @Test
        @DisplayName("闭包表没配 hierarchy —— 加载即拒（否则作者以为配上了）")
        void closureNeedsHierarchy() {
            assertThatThrownBy(() -> load("""
                      - name: a
                        from: depts
                        to: depts
                        from_columns: [parent_id]
                        to_columns: [dept_id]
                        cardinality: ManyToOne
                        nonportable_extensions:
                          - vendor_name: cairn
                            data:
                              closure: {table: dw.dept_closure}
                    """))
                    .hasMessageContaining("没有 hierarchy");
        }

        @Test
        @DisplayName("闭包表指向节点表本身 —— 加载即拒（那是把 dataset 名当表名写了）")
        void closureCannotBeTheNodeTable() {
            assertThatThrownBy(() -> load("""
                      - name: a
                        from: depts
                        to: depts
                        from_columns: [parent_id]
                        to_columns: [dept_id]
                        cardinality: ManyToOne
                        nonportable_extensions:
                          - vendor_name: cairn
                            data:
                              hierarchy: Dept
                              closure: {table: depts}
                    """))
                    .hasMessageContaining("节点表本身");
        }

        @Test
        @DisplayName("只给表名时列名走默认值 —— 少写两行不该有任何行为差别")
        void closureDefaultsColumns() {
            SemanticModel m = load("""
                      - name: a
                        from: depts
                        to: depts
                        from_columns: [parent_id]
                        to_columns: [dept_id]
                        cardinality: ManyToOne
                        nonportable_extensions:
                          - vendor_name: cairn
                            data:
                              hierarchy: Dept
                              closure: {table: dw.dept_closure}
                    """);
            var ct = m.hierarchyOf("Dept").closure();
            assertThat(ct).isNotNull();
            assertThat(ct.ancestorColumn()).isEqualTo("ancestor");
            assertThat(ct.descendantColumn()).isEqualTo("descendant");
        }

        @Test
        @DisplayName("闭包表两列同名 —— 加载即拒（否则展开永远只有种子自己）")
        void closureColumnsMustDiffer() {
            assertThatThrownBy(() -> load("""
                      - name: a
                        from: depts
                        to: depts
                        from_columns: [parent_id]
                        to_columns: [dept_id]
                        cardinality: ManyToOne
                        nonportable_extensions:
                          - vendor_name: cairn
                            data:
                              hierarchy: Dept
                              closure:
                                table: dw.dept_closure
                                ancestor: node
                                descendant: node
                    """))
                    .hasMessageContaining("不能是同一列");
        }
    }

    @Nested
    @DisplayName("反向边保留层级声明")
    class Reversed {

        @Test
        @DisplayName("reversed() 不丢 hierarchy —— 丢了会让「往上查」找不到绑定")
        void reversedKeepsHierarchy() {
            SemanticModel m = model();
            var rel = m.hierarchyOf("Dept");
            assertThat(rel).isNotNull();
            assertThat(rel.reversed().isHierarchy()).isTrue();
            assertThat(rel.reversed().hierarchy()).isEqualTo("Dept");
        }

        @Test
        @DisplayName("反向之后父子列对调 —— 那是对的，方向由列决定")
        void reversedSwapsColumns() {
            var rel = model().hierarchyOf("Dept");
            assertThat(rel.fromFields()).containsExactly("parent_id");
            assertThat(rel.toFields()).containsExactly("dept_id");
            assertThat(rel.reversed().fromFields()).containsExactly("dept_id");
            assertThat(rel.reversed().toFields()).containsExactly("parent_id");
        }

        @Test
        @DisplayName("reversed() 也不丢闭包表 —— 丢了「往上查」会退回递归")
        void reversedKeepsClosure() {
            String doc = MODEL.replace("data: {hierarchy: Dept}",
                    "data: {hierarchy: Dept, closure: dw.dept_closure}");
            try {
                var m = com.liusongbo.cairn.spec.ossie.OssieLoader.load(
                        new java.io.ByteArrayInputStream(
                                doc.getBytes(java.nio.charset.StandardCharsets.UTF_8)), "<c>");
                var rel = m.hierarchyOf("Dept");
                assertThat(rel.reversed().hasClosure()).isTrue();
                assertThat(rel.reversed().closure().table()).isEqualTo("dw.dept_closure");
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @Nested
    @DisplayName("权限：层级筛选读的树表也要守规矩")
    class Permissions {

        /** 在 depts（树表）上做行级收窄，看层级查询会不会漏掉它。 */
        private AccessPolicy policyOnTree() {
            return new AccessPolicy() {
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
                    if (d.name().equals("depts")) {
                        return new RowScope.Restricted(List.of(new Filter(
                                "depts.parent_id", Filter.Operator.EQ,
                                Filter.Value.text("d1"))));
                    }
                    return new RowScope.Unrestricted();
                }
            };
        }

        @Test
        @DisplayName("树表上的行级条件必须拼进 SQL —— 否则能顺着树读到没权限的部门")
        void treeRowScopeIsApplied() {
            var r = Cairn.compile(model(),
                    new MetricQuery(List.of("total_cost"), List.of(),
                            List.of(subtree(Filter.Value.text("d2"))), TimeGrain.DAY, null),
                    SqlDialect.POSTGRESQL, policyOnTree(), Principal.anonymous());

            assertThat(r).isInstanceOf(CompileResult.Compiled.class);
            String sql = ((CompileResult.Compiled) r).sql();
            // 树表上的策略条件被合并成一条普通筛选，加进 WHERE
            assertThat(sql).contains("\"t2\".\"parent_id\" = ?");
        }

        @Test
        @DisplayName("树表被判定一行都看不到时拒绝 —— 不能靠递归绕过")
        void deniedTreeBlocksQuery() {
            AccessPolicy denied = new AccessPolicy() {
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
                    return d.name().equals("depts")
                            ? new RowScope.Denied() : new RowScope.Unrestricted();
                }
            };
            var r = Cairn.compile(model(),
                    new MetricQuery(List.of("total_cost"), List.of(),
                            List.of(subtree(Filter.Value.text("d2"))), TimeGrain.DAY, null),
                    SqlDialect.POSTGRESQL, denied, Principal.anonymous());

            assertThat(r).isInstanceOf(CompileResult.Rejected.class);
            assertThat(((CompileResult.Rejected) r).primaryReason())
                    .isEqualTo(RejectionReason.ROW_SCOPE_DENIED);
        }
    }

    @Nested
    @DisplayName("体检：锚点必须是节点主键")
    class AnchorLint {

        /**
         * 拼一份带层级声明的模型。
         *
         * <p>用 {@code String.join} 而不是文本块拼接：文本块插进另一个文本块的
         * 中间时，公共缩进按**每一段各自算**，拼出来会错位（实测就会生成
         * 一份解析不了的 YAML）。这种拼法没有隐式缩进，多一行少一行都看得见。
         */
        private String doc(String primaryKeyLine, String toColumn) {
            return String.join("\n", List.of(
                    "version: \"0.3.0.dev0\"",
                    "name: bad_anchor",
                    "datasets:",
                    "  - name: depts",
                    "    source: dw.dim_depts",
                    primaryKeyLine,
                    "    fields:",
                    "      - name: dept_id",
                    "        expression: {sql: dept_id}",
                    "      - name: parent_id",
                    "        expression: {sql: parent_id}",
                    "      - name: label",
                    "        expression: {sql: label}",
                    "relationships:",
                    "  - name: dept_parent",
                    "    from: depts",
                    "    to: depts",
                    "    from_columns: [parent_id]",
                    "    to_columns: [" + toColumn + "]",
                    "    cardinality: ManyToOne",
                    "    nonportable_extensions:",
                    "      - vendor_name: cairn",
                    "        data: {hierarchy: Dept}",
                    ""));
        }

        private List<com.liusongbo.cairn.spec.ossie.ModelLint.Finding> lint(String yaml) {
            try {
                var m = com.liusongbo.cairn.spec.ossie.OssieLoader.load(
                        new java.io.ByteArrayInputStream(
                                yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8)), "<a>");
                return com.liusongbo.cairn.spec.ossie.ModelLint.check(m);
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }

        @Test
        @DisplayName("锚在非主键列上是阻断项 —— 展开的是另一棵树")
        void nonKeyAnchorIsBlocking() {
            var findings = lint(doc("    primary_key: [dept_id]", "label"));
            assertThat(findings)
                    .filteredOn(f -> f.code() == com.liusongbo.cairn.spec.ossie.ModelLint.Code.HIERARCHY_ANCHOR)
                    .singleElement()
                    .satisfies(f -> {
                        assertThat(f.severity())
                                .isEqualTo(com.liusongbo.cairn.spec.ossie.ModelLint.Severity.BLOCKING);
                        assertThat(f.problem()).contains("另一棵树");
                        assertThat(f.suggested()).contains("dept_id");
                    });
        }

        @Test
        @DisplayName("锚在主键上不报")
        void keyAnchorIsClean() {
            var findings = lint(doc("    primary_key: [dept_id]", "dept_id"));
            assertThat(findings)
                    .noneMatch(f -> f.code() == com.liusongbo.cairn.spec.ossie.ModelLint.Code.HIERARCHY_ANCHOR);
        }

        @Test
        @DisplayName("没声明主键：只是没法核对，不是断言错了 —— 质量项")
        void missingPrimaryKeyIsQualityOnly() {
            var findings = lint(doc("    # 没有主键", "dept_id"));
            assertThat(findings)
                    .filteredOn(f -> f.code()
                            == com.liusongbo.cairn.spec.ossie.ModelLint.Code.HIERARCHY_ANCHOR_UNVERIFIED)
                    .singleElement()
                    .satisfies(f -> assertThat(f.severity())
                            .isEqualTo(com.liusongbo.cairn.spec.ossie.ModelLint.Severity.QUALITY));
            assertThat(findings)
                    .noneMatch(f -> f.code() == com.liusongbo.cairn.spec.ossie.ModelLint.Code.HIERARCHY_ANCHOR);
        }
    }

    @Nested
    @DisplayName("编译期：锚点不是主键时拒绝")
    class AnchorRejection {

        private static final String BAD = """
                version: "0.3.0.dev0"
                name: bad_anchor
                datasets:
                  - name: depts
                    source: dw.dim_depts
                    primary_key: [dept_id]
                    fields:
                      - name: dept_id
                        expression: {sql: dept_id}
                        datatype: String
                      - name: parent_id
                        expression: {sql: parent_id}
                        datatype: String
                      - name: label
                        expression: {sql: label}
                        datatype: String
                  - name: costs
                    source: dw.fact_costs
                    primary_key: [id]
                    fields:
                      - name: id
                        expression: {sql: id}
                        datatype: Integer
                      - name: dept_id
                        expression: {sql: dept_id}
                        datatype: String
                      - name: amount
                        expression: {sql: amount}
                        datatype: Decimal
                    metrics:
                      - name: total_cost
                        expression: {sql: SUM(amount)}
                        datatype: Decimal
                relationships:
                  - name: dept_parent
                    from: depts
                    to: depts
                    from_columns: [parent_id]
                    to_columns: [label]
                    cardinality: ManyToOne
                    nonportable_extensions:
                      - vendor_name: cairn
                        data: {hierarchy: Dept}
                """;

        @Test
        @DisplayName("锚在非主键列 -> HIERARCHY_ANCHOR，由模型作者修")
        void nonKeyAnchorIsRejected() throws Exception {
            var m = com.liusongbo.cairn.spec.ossie.OssieLoader.load(
                    new java.io.ByteArrayInputStream(
                            BAD.getBytes(java.nio.charset.StandardCharsets.UTF_8)), "<bad>");
            var r = Cairn.compile(m,
                    new MetricQuery(List.of("total_cost"), List.of(),
                            List.of(subtree(Filter.Value.text("d2"))), TimeGrain.DAY, null),
                    SqlDialect.POSTGRESQL, Policies.open(), Principal.anonymous());

            assertThat(r).isInstanceOf(CompileResult.Rejected.class);
            var rejected = (CompileResult.Rejected) r;
            assertThat(rejected.primaryReason()).isEqualTo(RejectionReason.HIERARCHY_ANCHOR);
            assertThat(rejected.primaryReason().fixableBy())
                    .isEqualTo(RejectionReason.FixableBy.MODEL_AUTHOR);
            assertThat(rejected.diagnostics().get(0).message())
                    .contains("label").contains("主键");
        }
    }
}
