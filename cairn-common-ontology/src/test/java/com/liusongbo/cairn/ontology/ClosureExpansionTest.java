package com.liusongbo.cairn.ontology;

import com.liusongbo.cairn.spec.Cairn;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.ir.TimeGrain;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import com.liusongbo.cairn.spec.plan.CompileResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 本体闭包在编译期的展开。
 *
 * <p>端到端验证：模型里的字段声明所属概念 → 本体声明继承 →
 * 编译时把 {@code = 'TechDept'} 展开成 {@code IN (...)}。
 */
@DisplayName("闭包展开")
class ClosureExpansionTest {

    /**
     * 模型：depts 表的 category 字段声明属于 Dept 概念。
     *
     * <p>用 {@code nonportable_extensions} 承载概念归属 ——
     * 不改 Ossie core spec（ADR-0013）。
     */
    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: dept_model
            datasets:
              - name: depts
                source: dw.depts
                primary_key: [id]
                fields:
                  - name: id
                    expression: {sql: id}
                  - name: category
                    expression: {sql: category}
                    datatype: String
                    nonportable_extensions:
                      - vendor_name: cairn
                        data:
                          concept: Dept
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
                metrics:
                  - name: total
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
            """;

    private static final String ONTOLOGY = """
            name: dept
            ontology:
              - concept: Dept
                type: EntityType
              - concept: TechDept
                type: EntityType
                extends: [Dept]
              - concept: RndDept
                type: EntityType
                extends: [TechDept]
              - concept: SalesDept
                type: EntityType
                extends: [Dept]
            """;

    private static SemanticModel model() {
        try {
            return OssieLoader.load(new ByteArrayInputStream(
                    MODEL.getBytes(StandardCharsets.UTF_8)), "<model>");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Ontology ontology() {
        try {
            return Ontology.load(new ByteArrayInputStream(
                    ONTOLOGY.getBytes(StandardCharsets.UTF_8)), "<ontology>");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static MetricQuery filterBy(String value) {
        return new MetricQuery(List.of("total"), List.of(),
                List.of(new Filter("depts.category", Filter.Operator.EQ,
                        Filter.Value.text(value))),
                TimeGrain.DAY, null);
    }

    private static CompileResult.Compiled compileWith(MetricQuery q, Ontology o) {
        var r = Cairn.compile(model(), q, SqlDialect.POSTGRESQL,
                Policies.open(), Principal.anonymous(), o);
        assertThat(r).isInstanceOf(CompileResult.Compiled.class);
        return (CompileResult.Compiled) r;
    }

    private static String sqlWith(MetricQuery q, Ontology o) {
        return compileWith(q, o).sql();
    }

    /**
     * 展开出来的**值**在参数里，不在 SQL 文本里 —— 那是正确的做法（防注入）。
     *
     * <p>所以断言要看 params。之前写成「SQL 里含 RndDept」是错的：
     * 那样断言会失败，而失败的原因恰恰是代码做对了。
     */
    private static List<String> valuesOf(MetricQuery q, Ontology o) {
        return compileWith(q, o).params().stream()
                .map(String::valueOf)
                .toList();
    }

    @Nested
    @DisplayName("展开")
    class Expanding {

        @Test
        @DisplayName("按父概念筛选 → IN (父, 所有子)")
        void parentExpandsToChildren() {
            var sql = sqlWith(filterBy("TechDept"), ontology());
            var values = valuesOf(filterBy("TechDept"), ontology());

            // SQL 里是占位符（正确），值在 params 里
            assertThat(sql).contains("IN (?, ?)");
            assertThat(values)
                    .as("TechDept 与它的子类型 RndDept —— **不能含 SalesDept**。"
                            + "上一版用字段的根概念做闭包，把 SalesDept 也算了进来，"
                            + "而那样会扩大查询范围、拿到本不该有的数据")
                    .containsExactlyInAnyOrder("TechDept", "RndDept")
                    .doesNotContain("SalesDept");
        }

        @Test
        @DisplayName("按根概念筛选 → 包含全部后代")
        void rootExpandsToAllDescendants() {
            var values = valuesOf(filterBy("Dept"), ontology());

            assertThat(values)
                    .containsExactlyInAnyOrder("Dept", "TechDept", "RndDept", "SalesDept");
        }

        @Test
        @DisplayName("叶子概念不展开")
        void leafNoExpansion() {
            var sql = sqlWith(filterBy("RndDept"), ontology());

            // 叶子没有子类型 → 仍是等值（一个占位符），不是 IN
            assertThat(sql).doesNotContain("IN (");
            assertThat(sql).contains(" = ?");
        }

        @Test
        @DisplayName("值不是概念名时不展开")
        void nonConceptValueNoExpansion() {
            // 「华东」不是 Dept 闭包里的概念
            var sql = sqlWith(filterBy("华东"), ontology());

            assertThat(sql)
                    .as("用户筛一个普通值时不该被当成概念展开")
                    .doesNotContain("IN (");
        }

        @Test
        @DisplayName("没有本体时不展开 —— 行为与不带本体完全一致")
        void noOntologyNoExpansion() {
            var withNone = Cairn.compile(model(), filterBy("TechDept"),
                    SqlDialect.POSTGRESQL, Policies.open(), Principal.anonymous());
            var withEmpty = Cairn.compile(model(), filterBy("TechDept"),
                    SqlDialect.POSTGRESQL, Policies.open(), Principal.anonymous(),
                    Ontology.empty());

            assertThat(((CompileResult.Compiled) withNone).sql())
                    .as("空本体等同于没有本体")
                    .isEqualTo(((CompileResult.Compiled) withEmpty).sql());
        }
    }

    @Nested
    @DisplayName("不展开的操作符")
    class NonExpandingOperators {

        @Test
        @DisplayName("!= 不展开 —— 会扩大排除范围")
        void notEqualDoesNotExpand() {
            var q = new MetricQuery(List.of("total"), List.of(),
                    List.of(new Filter("depts.category", Filter.Operator.NE,
                            Filter.Value.text("TechDept"))),
                    TimeGrain.DAY, null);

            var sql = sqlWith(q, ontology());

            assertThat(sql)
                    .as("用户说「不是技术体系」时，他不知道 RndDept 是子类型。"
                            + "展开成 NOT IN 会多排除一个他本没想排除的值")
                    .doesNotContain("NOT IN");
        }

        @Test
        @DisplayName("IN 不重复展开 —— 用户已经明确列了候选")
        void inIsLeftAlone() {
            var q = new MetricQuery(List.of("total"), List.of(),
                    List.of(new Filter("depts.category", Filter.Operator.IN,
                            new Filter.Value.List(List.of(Filter.Value.text("TechDept"))))),
                    TimeGrain.DAY, null);

            var sql = sqlWith(q, ontology());

            // IN 保持一条，不会因为展开变成两条
            assertThat(sql).contains("IN (");
            assertThat(sql).doesNotContain("RndDept");
        }
    }

    @Nested
    @DisplayName("字段无概念归属")
    class NoConceptOnField {

        @Test
        @DisplayName("没有 concept 的字段不展开")
        void plainFieldNotExpanded() {
            // id 字段没声明 concept
            var q = new MetricQuery(List.of("total"), List.of(),
                    List.of(new Filter("depts.id", Filter.Operator.EQ,
                            Filter.Value.text("TechDept"))),
                    TimeGrain.DAY, null);

            var sql = sqlWith(q, ontology());

            assertThat(sql).doesNotContain("IN (");
        }
    }

    @Nested
    @DisplayName("与权限的顺序")
    class WithPermissions {

        @Test
        @DisplayName("对象级拒绝先于展开 —— 展开不该绕过权限")
        void denialBeforeExpansion() {
            // 策略拒绝 depts 这张表
            var denyAll = new com.liusongbo.cairn.spec.auth.AccessPolicy() {
                @Override
                public Verdict canUseMetric(Principal p, SemanticModel m,
                                            com.liusongbo.cairn.spec.model.Metric metric) {
                    return Verdict.DENY;
                }

                @Override
                public Verdict canUseDataset(Principal p, SemanticModel m,
                                             com.liusongbo.cairn.spec.model.Dataset d) {
                    return Verdict.DENY;
                }

                @Override
                public com.liusongbo.cairn.spec.auth.RowScope rowScope(
                        Principal p, SemanticModel m, com.liusongbo.cairn.spec.model.Dataset d) {
                    return new com.liusongbo.cairn.spec.auth.RowScope.Denied();
                }
            };

            var r = Cairn.compile(model(), filterBy("TechDept"),
                    SqlDialect.POSTGRESQL, denyAll, Principal.anonymous(), ontology());

            assertThat(r)
                    .as("权限检查在展开之前 —— 展开出来的子概念不能绕过对象级权限")
                    .isInstanceOf(CompileResult.Rejected.class);
        }
    }
}
