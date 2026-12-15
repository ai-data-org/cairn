package com.liusongbo.cairn.spec.tool;

import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.ir.ConceptClosure;
import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import com.liusongbo.cairn.spec.plan.CompileResult;
import com.liusongbo.cairn.spec.plan.RejectionReason;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link Toolbox} 的边界：安全维度判定必须与真编译**逐条一致**。
 *
 * <h2>这组测试守的是什么</h2>
 *
 * <p>{@code get_dimensions} 的承诺是「返回的维度拿去查一定能编译」。
 * 如果它另写一套判定逻辑，就会有两条规则，而两条规则的分歧表现是
 * <b>agent 被告知安全、真查却被拒绝</b>。
 *
 * <p>所以这里的核心断言是：安全列表里的每一项都真能编译；
 * 不安全列表里的每一项都真被拒绝，且拒绝原因就是报告的那个。
 */
@DisplayName("Toolbox：给 agent 的视图")
class ToolboxTest {

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: toolbox_fixture
            datasets:
              - name: orders
                source: fact_orders
                primary_key: [order_id]
                fields:
                  - name: order_id
                    expression: {sql: order_id}
                  - name: region
                    expression: {sql: region}
                    datatype: String
                metrics:
                  - name: revenue
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
              - name: order_items
                source: fact_items
                primary_key: [item_id]
                fields:
                  - name: item_id
                    expression: {sql: item_id}
                  - name: order_id
                    expression: {sql: order_id}
                  - name: qty
                    expression: {sql: qty}
                    datatype: Integer
                metrics:
                  - name: item_qty
                    expression: {sql: SUM(qty)}
                    datatype: Integer
            relationships:
              - name: items_to_orders
                from: order_items
                to: orders
                from_columns: [order_id]
                to_columns: [order_id]
                cardinality: MANY_TO_ONE
            """;

    private com.liusongbo.cairn.spec.model.SemanticModel model;
    private final Principal who = Principal.anonymous();

    @BeforeEach
    void setUp() throws Exception {
        model = OssieLoader.load(
                new ByteArrayInputStream(MODEL.getBytes(StandardCharsets.UTF_8)),
                "<toolbox-test>");
    }

    @Nested
    @DisplayName("listMetrics")
    class ListMetrics {

        @Test
        @DisplayName("列出全部指标并带所属表；可加性如实反映")
        void lists() {
            var metrics = Toolbox.listMetrics(model, Policies.open(), who);

            assertThat(metrics).hasSize(2);
            assertThat(metrics).extracting(Toolbox.MetricSummary::name)
                    .containsExactlyInAnyOrder("revenue", "item_qty");
            assertThat(metrics).allSatisfy(m -> {
                assertThat(m.dataset()).isNotNull();
                assertThat(m.forbidden()).isFalse();
            });
        }

        @Test
        @DisplayName("全拒策略下仍然列出，但标记 forbidden")
        void denied() {
            var metrics = Toolbox.listMetrics(model, Policies.denyAll(), who);

            assertThat(metrics).isNotEmpty();
            assertThat(metrics).allSatisfy(m -> assertThat(m.forbidden()).isTrue());
        }
    }

    @Nested
    @DisplayName("scanDimensions —— 安全判定必须等于真编译")
    class ScanDimensions {

        @Test
        @DisplayName("每个安全维度都真能编译通过")
        void safeImpliesCompiles() {
            var scan = Toolbox.scanDimensions(model, model.metric("revenue").orElseThrow(),
                    Policies.open(), who, ConceptClosure.none(), SqlDialect.MYSQL);

            assertThat(scan.safe()).isNotEmpty();
            for (var dim : scan.safe()) {
                var r = com.liusongbo.cairn.spec.Cairn.compile(model,
                        new com.liusongbo.cairn.spec.ir.MetricQuery(
                                java.util.List.of("revenue"), java.util.List.of(dim.name()),
                                java.util.List.of(), com.liusongbo.cairn.spec.ir.TimeGrain.DAY, null),
                        SqlDialect.MYSQL, Policies.open(), who, ConceptClosure.none());
                assertThat(r).as("安全列表里的 %s 编译失败了", dim.name())
                        .isInstanceOf(CompileResult.Compiled.class);
            }
        }

        @Test
        @DisplayName("每个不安全维度：真被拒绝，且报告的原因就是主拒绝原因")
        void unsafeImpliesRejectedWithSameReason() {
            var scan = Toolbox.scanDimensions(model, model.metric("revenue").orElseThrow(),
                    Policies.open(), who, ConceptClosure.none(), SqlDialect.MYSQL);

            assertThat(scan.unsafe()).isNotEmpty();
            for (var dim : scan.unsafe()) {
                var r = com.liusongbo.cairn.spec.Cairn.compile(model,
                        new com.liusongbo.cairn.spec.ir.MetricQuery(
                                java.util.List.of("revenue"), java.util.List.of(dim.name()),
                                java.util.List.of(), com.liusongbo.cairn.spec.ir.TimeGrain.DAY, null),
                        SqlDialect.MYSQL, Policies.open(), who, ConceptClosure.none());
                assertThat(r).as("不安全列表里的 %s 居然编译过了", dim.name())
                        .isInstanceOf(CompileResult.Rejected.class);
                var rejected = (CompileResult.Rejected) r;
                assertThat(rejected.primaryReason())
                        .as("报告的原因与真编译不一致：%s", dim.name())
                        .isEqualTo(dim.reason());
            }
        }

        @Test
        @DisplayName("**承诺的完整版**：安全维度两两/三三组合也都要能编译")
        void safeDimensionsCompose() throws Exception {
            // get_dimensions 对 agent 说的是「直接用返回的维度做 groupBy
            // 一定能编译通过」。实现是逐个验的，所以这里把组合也验一遍 ——
            // 一条兑现不了的硬承诺，比没有承诺更糟：agent 会信它。
            var retail = com.liusongbo.cairn.spec.ossie.OssieLoader.load(
                    java.nio.file.Path.of("../examples/retail/03-model.yaml"));

            for (String metricName : retail.metrics().keySet()) {
                var scan = Toolbox.scanDimensions(retail, retail.metric(metricName).orElseThrow(),
                        Policies.open(), who, ConceptClosure.none(), SqlDialect.MYSQL);
                List<String> safe = scan.safe().stream()
                        .map(Toolbox.DimensionOption::name).toList();

                for (int i = 0; i < safe.size(); i++) {
                    for (int j = i + 1; j < safe.size(); j++) {
                        assertCompiles(retail, metricName, List.of(safe.get(i), safe.get(j)));
                        for (int k = j + 1; k < safe.size(); k++) {
                            assertCompiles(retail, metricName,
                                    List.of(safe.get(i), safe.get(j), safe.get(k)));
                        }
                    }
                }
            }
        }

        private void assertCompiles(com.liusongbo.cairn.spec.model.SemanticModel m, String metric,
                                    List<String> dims) {
            var r = com.liusongbo.cairn.spec.Cairn.compile(m,
                    new com.liusongbo.cairn.spec.ir.MetricQuery(List.of(metric), dims,
                            List.of(), com.liusongbo.cairn.spec.ir.TimeGrain.DAY, null),
                    SqlDialect.MYSQL, Policies.open(), who, ConceptClosure.none());
            assertThat(r)
                    .as("get_dimensions 说 %s 可以按 %s 拆，但真编译被拒了", metric, dims)
                    .isInstanceOf(CompileResult.Compiled.class);
        }

        @Test
        @DisplayName("安全 + 不安全 = 全部字段，没有维度被静默吞掉")
        void nothingSilentlyDropped() {
            var scan = Toolbox.scanDimensions(model, model.metric("revenue").orElseThrow(),
                    Policies.open(), who, ConceptClosure.none(), SqlDialect.MYSQL);

            long total = model.datasets().values().stream()
                    .mapToLong(d -> d.fields().size()).sum();
            assertThat(scan.safe().size() + scan.unsafe().size())
                    .as("有维度既不在安全也不在不安全里 —— 那会让 agent 以为它不存在")
                    .isEqualTo((int) total);
        }
    }

    @Nested
    @DisplayName("required —— 必须带上的维度")
    class Required {

        /** 一个窗口函数指标：它必须按 d 分组才查得了。 */
        private static final String WINDOW_MODEL = """
                version: "0.3.0.dev0"
                name: win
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
                      - name: plain
                        expression: {sql: SUM(amount)}
                        datatype: Decimal
                """;

        private com.liusongbo.cairn.spec.model.SemanticModel winModel() throws Exception {
            return com.liusongbo.cairn.spec.ossie.OssieLoader.load(
                    new java.io.ByteArrayInputStream(
                            WINDOW_MODEL.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    "<win>");
        }

        @Test
        @DisplayName("窗口函数指标：排序依据那个维度标 required，并说清为什么")
        void marksWindowOrderBy() throws Exception {
            var model = winModel();
            var scan = Toolbox.scanDimensions(model, model.metric("cum").orElseThrow(),
                    com.liusongbo.cairn.spec.auth.Policies.open(),
                    com.liusongbo.cairn.spec.auth.Principal.anonymous(),
                    com.liusongbo.cairn.spec.ir.ConceptClosure.none(),
                    com.liusongbo.cairn.spec.emit.SqlDialect.MYSQL);

            var d = scan.safe().stream()
                    .filter(o -> o.name().equals("orders.d"))
                    .findFirst().orElseThrow();
            assertThat(d.required()).isTrue();
            assertThat(d.requiredReason())
                    .as("必须说清为什么 —— agent 要照着它去改")
                    .contains("窗口函数").contains("orders.d");
        }

        @Test
        @DisplayName("普通指标不标 required —— 不能误伤")
        void plainMetricNotRequired() throws Exception {
            var model = winModel();
            var scan = Toolbox.scanDimensions(model, model.metric("plain").orElseThrow(),
                    com.liusongbo.cairn.spec.auth.Policies.open(),
                    com.liusongbo.cairn.spec.auth.Principal.anonymous(),
                    com.liusongbo.cairn.spec.ir.ConceptClosure.none(),
                    com.liusongbo.cairn.spec.emit.SqlDialect.MYSQL);

            assertThat(scan.safe())
                    .as("SUM(amount) 不需要任何维度")
                    .allSatisfy(o -> assertThat(o.required()).isFalse());
        }

        @Test
        @DisplayName("**required 的承诺**：去掉它，这个指标编译必失败")
        void requiredImpliesRemovingItFails() throws Exception {
            var model = winModel();
            var metric = model.metric("cum").orElseThrow();
            var scan = Toolbox.scanDimensions(model, metric,
                    com.liusongbo.cairn.spec.auth.Policies.open(),
                    com.liusongbo.cairn.spec.auth.Principal.anonymous(),
                    com.liusongbo.cairn.spec.ir.ConceptClosure.none(),
                    com.liusongbo.cairn.spec.emit.SqlDialect.MYSQL);

            var req = scan.safe().stream()
                    .filter(Toolbox.DimensionOption::required)
                    .toList();
            assertThat(req).isNotEmpty();

            for (var d : req) {
                // 去掉这个维度 → 必须被拒
                var without = com.liusongbo.cairn.spec.Cairn.compile(model,
                        new com.liusongbo.cairn.spec.ir.MetricQuery(
                                java.util.List.of(metric.name()), java.util.List.of(),
                                java.util.List.of(), com.liusongbo.cairn.spec.ir.TimeGrain.DAY, null),
                        com.liusongbo.cairn.spec.emit.SqlDialect.MYSQL,
                        com.liusongbo.cairn.spec.auth.Policies.open(),
                        com.liusongbo.cairn.spec.auth.Principal.anonymous(),
                        com.liusongbo.cairn.spec.ir.ConceptClosure.none());
                assertThat(without).as("required 的 %s 去掉后居然能编译", d.name())
                        .isInstanceOf(com.liusongbo.cairn.spec.plan.CompileResult.Rejected.class);

                // 带上它 → 必须能编译
                var with = com.liusongbo.cairn.spec.Cairn.compile(model,
                        new com.liusongbo.cairn.spec.ir.MetricQuery(
                                java.util.List.of(metric.name()), java.util.List.of(d.name()),
                                java.util.List.of(), com.liusongbo.cairn.spec.ir.TimeGrain.DAY, null),
                        com.liusongbo.cairn.spec.emit.SqlDialect.MYSQL,
                        com.liusongbo.cairn.spec.auth.Policies.open(),
                        com.liusongbo.cairn.spec.auth.Principal.anonymous(),
                        com.liusongbo.cairn.spec.ir.ConceptClosure.none());
                assertThat(with).as("带上 required 的 %s 也编译不了", d.name())
                        .isInstanceOf(com.liusongbo.cairn.spec.plan.CompileResult.Compiled.class);
            }
        }
    }

    @Nested
    @DisplayName("拒绝的修复分级 —— fixableBy")
    class FixableBy {

        private com.liusongbo.cairn.spec.plan.CompileResult run(String... args) {
            // 简化：直接调答案解析路径
            return null;
        }

        @Test
        @DisplayName("每个原因都有明确的修复人 —— 不能有「不知道谁修」")
        void everyReasonHasOwner() {
            for (var r : RejectionReason.values()) {
                assertThat(r.fixableBy())
                        .as("%s 没标修复人", r)
                        .isNotNull();
            }
        }

        @Test
        @DisplayName("**AGENT 类必须真的能被 agent 修复** —— 建议里要有可执行的动作")
        void agentReasonsHaveActionableSuggestion() {
            for (var r : RejectionReason.values()) {
                if (r.fixableBy() != RejectionReason.FixableBy.AGENT) {
                    continue;
                }
                // 建议不能是「联系管理员」这类 agent 做不到的话
                assertThat(r.suggestionTemplate())
                        .as("%s 标成 AGENT，但建议让 agent 做不了事", r)
                        .doesNotContain("联系管理员")
                        .doesNotContain("请稍后重试");
            }
        }

        @Test
        @DisplayName("MODEL_AUTHOR / ADMIN 类，建议里必须指向「找谁」")
        void nonAgentReasonsPointToSomeone() {
            for (var r : RejectionReason.values()) {
                var who = r.fixableBy();
                if (who == RejectionReason.FixableBy.AGENT) {
                    continue;
                }
                assertThat(r.suggestionTemplate())
                        .as("%s 标成 %s，但建议没说该找谁", r, who)
                        .satisfiesAnyOf(
                                s -> assertThat(s).contains("管理员"),
                                s -> assertThat(s).contains("模型"),
                                s -> assertThat(s).contains("补上"),
                                s -> assertThat(s).contains("配置"));
            }
        }

        @Test
        @DisplayName("INVALID_QUERY：recoverable=false 但 fixableBy=AGENT —— 两个字段语义不同")
        void invalidQueryIsAgentButNotRecoverable() {
            // recoverable 回答「这个请求能不能改好」
            // fixableBy 回答「改的人是谁」
            // 调用方 bug 就是：修的人是 agent，但这不该发生
            assertThat(RejectionReason.INVALID_QUERY.isRecoverable()).isFalse();
            assertThat(RejectionReason.INVALID_QUERY.fixableBy())
                    .isEqualTo(RejectionReason.FixableBy.AGENT);
        }

        @Test
        @DisplayName("MISSING_CARDINALITY 是模型问题，不是查询问题")
        void missingCardinalityIsModelAuthor() {
            assertThat(RejectionReason.MISSING_CARDINALITY.fixableBy())
                    .isEqualTo(RejectionReason.FixableBy.MODEL_AUTHOR);
        }

        @Test
        @DisplayName("explain 把 fixableBy 透出来")
        void explainExposesFixableBy() {
            var rejected = (com.liusongbo.cairn.spec.plan.CompileResult.Rejected)
                    com.liusongbo.cairn.spec.Cairn.compile(model,
                            new com.liusongbo.cairn.spec.ir.MetricQuery(
                                    java.util.List.of("revenue"),
                                    java.util.List.of("order_items.qty"),
                                    java.util.List.of(),
                                    com.liusongbo.cairn.spec.ir.TimeGrain.DAY, null),
                            com.liusongbo.cairn.spec.emit.SqlDialect.MYSQL,
                            com.liusongbo.cairn.spec.auth.Policies.open(), who,
                            com.liusongbo.cairn.spec.ir.ConceptClosure.none());

            var ex = Toolbox.explain(rejected);

            assertThat(ex.fixableBy()).isEqualTo("AGENT");
            assertThat(ex.recoverable()).isTrue();
        }
    }

    @Nested
    @DisplayName("joinPaths —— 路径推理")
    class JoinPaths {

        @Test
        @DisplayName("两跳安全路径：每一步都是 MANY_TO_ONE")
        void safePath() {
            var paths = Toolbox.joinPaths(model, "order_items", "orders", 100);

            assertThat(paths).hasSize(1);
            var p = paths.get(0);
            assertThat(p.provenSafe()).isTrue();
            assertThat(p.steps()).singleElement().satisfies(st -> {
                assertThat(st.relationship()).isEqualTo("items_to_orders");
                assertThat(st.expands()).isFalse();
            });
        }

        @Test
        @DisplayName("反向走一对多 → 不安全，并指出是哪一步")
        void unsafeReverse() {
            // orders → order_items 是反着走 items_to_orders，基数变成 ONE_TO_MANY
            var paths = Toolbox.joinPaths(model, "orders", "order_items", 100);

            assertThat(paths).hasSize(1);
            var p = paths.get(0);
            assertThat(p.provenSafe()).isFalse();
            assertThat(p.steps().get(0).expands()).isTrue();
            assertThat(p.riskNotes())
                    .as("要说清是哪一步放大、为什么")
                    .singleElement().satisfies(n -> assertThat(n).contains("ONE_TO_MANY"));
        }

        @Test
        @DisplayName("反向边名不带 :reversed 后缀 —— 那个名字在模型里不存在")
        void stripsReversedSuffix() {
            var paths = Toolbox.joinPaths(model, "orders", "order_items", 100);

            assertThat(paths.get(0).steps().get(0).relationship())
                    .as("暴露 :reversed 会让 agent 去改一个写错的名字")
                    .isEqualTo("items_to_orders");
        }

        @Test
        @DisplayName("同一张表 → 零步路径，安全")
        void sameDataset() {
            var paths = Toolbox.joinPaths(model, "orders", "orders", 100);

            assertThat(paths).hasSize(1);
            assertThat(paths.get(0).steps()).isEmpty();
            assertThat(paths.get(0).provenSafe()).isTrue();
        }

        @Test
        @DisplayName("不认识的表 → 空列表（不是异常）")
        void unknownDataset() {
            assertThat(Toolbox.joinPaths(model, "orders", "ghost", 100)).isEmpty();
            assertThat(Toolbox.joinPaths(model, "ghost", "orders", 100)).isEmpty();
        }

        @Test
        @DisplayName("路径爆炸时明确报错，而不是悄悄只返回一部分")
        void tooManyPaths() {
            assertThatThrownBy(() -> Toolbox.joinPaths(model, "order_items", "orders", 0))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("超过");
        }
    }

    @Nested
    @DisplayName("safeDimensionNames")
    class SafeNames {

        @Test
        @DisplayName("只含安全维度名；未知指标抛异常而不是返回空")
        void names() {
            var names = Toolbox.safeDimensionNames(model, "revenue",
                    Policies.open(), who, ConceptClosure.none(), SqlDialect.MYSQL);

            assertThat(names).contains("orders.region");
            assertThat(names).doesNotContain("order_items.qty");

            assertThatThrownBy(() -> Toolbox.safeDimensionNames(model, "ghost",
                    Policies.open(), who, ConceptClosure.none(), SqlDialect.MYSQL))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("ghost");
        }
    }

    @Nested
    @DisplayName("safeFilterFields")
    class SafeFilters {

        @Test
        @DisplayName("筛选字段只含能编译的，且同样是逐个试出来的")
        void filters() {
            var fields = Toolbox.safeFilterFields(model, "revenue",
                    Policies.open(), who, ConceptClosure.none(), SqlDialect.MYSQL);

            assertThat(fields).contains("orders.region");
        }
    }

    @Nested
    @DisplayName("explain")
    class Explain {

        @Test
        @DisplayName("拒绝解释带原因、建议与可恢复性")
        void explains() {
            var rejected = (CompileResult.Rejected) com.liusongbo.cairn.spec.Cairn.compile(model,
                    new com.liusongbo.cairn.spec.ir.MetricQuery(
                            java.util.List.of("revenue"), java.util.List.of("order_items.qty"),
                            java.util.List.of(), com.liusongbo.cairn.spec.ir.TimeGrain.DAY, null),
                    SqlDialect.MYSQL, Policies.open(), who, ConceptClosure.none());

            var ex = Toolbox.explain(rejected);

            assertThat(ex.reason()).isEqualTo(RejectionReason.UNSAFE_FANOUT.name());
            assertThat(ex.explain()).isNotBlank();
            assertThat(ex.suggestion()).isNotBlank();
            assertThat(ex.recoverable()).isTrue();
            assertThat(ex.diagnostics()).isNotEmpty();
        }
    }
}
