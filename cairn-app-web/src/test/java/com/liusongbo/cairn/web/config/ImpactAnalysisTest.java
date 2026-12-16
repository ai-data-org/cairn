package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.model.SemanticModel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 发布影响面的测试。见 ADR-0011。
 *
 * <p>这一组验的是**判定逻辑**：什么算回归、什么算修复、什么跳过。
 * 它是「发布前能看到代价」这件事的唯一保证 —— 判错了，发布者会以为没事。
 */
@DisplayName("发布影响面")
class ImpactAnalysisTest {

    /** 一个健康的模型：一条 ManyToOne 关系。 */
    private static final String GOOD = """
            version: "0.3.0.dev0"
            name: m
            datasets:
              - name: orders
                source: dw.orders
                primary_key: [id]
                fields:
                  - {name: id, expression: {sql: id}}
                  - {name: cust_id, expression: {sql: cust_id}}
                  - {name: amount, expression: {sql: amount}, datatype: Decimal}
                metrics:
                  - {name: revenue, expression: {sql: SUM(amount)}}
                  - {name: broken_metric, expression: {sql: SUM(amount)}}
              - name: customers
                source: dw.customers
                primary_key: [id]
                fields:
                  - {name: id, expression: {sql: id}}
                  - {name: region, expression: {sql: region}, datatype: String}
            relationships:
              - name: order_to_customer
                from: orders
                to: customers
                from_columns: [cust_id]
                to_columns: [id]
                cardinality: ManyToOne
            """;

    /** 同一个模型，但把关系的 cardinality 删了 —— 这是典型的「发布后开始被拒」。 */
    private static final String MISSING_CARDINALITY = GOOD.replace(
            "    cardinality: ManyToOne\n", "");

    private static SemanticModel load(String yaml) {
        return ModelDocuments.validate(yaml);
    }

    private static ImpactAnalysis.Sample s(String metrics, String by) {
        return new ImpactAnalysis.Sample(List.of(metrics),
                by.isEmpty() ? List.of() : List.of(by), "COMPILED");
    }

    @Nested
    @DisplayName("回归检测")
    class Regressions {

        @Test
        @DisplayName("删掉基数 → 用那条关系的查询变成回归")
        void droppingCardinalityCausesRegression() {
            var report = ImpactAnalysis.analyze(
                    load(GOOD), load(MISSING_CARDINALITY),
                    List.of(s("revenue", "customers.region")),
                    SqlDialect.POSTGRESQL);

            assertThat(report.hasRegressions()).isTrue();
            assertThat(report.regressions()).hasSize(1);
            assertThat(report.regressions().get(0).reason())
                    .as("原因要说清楚是缺基数")
                    .isEqualTo("MISSING_CARDINALITY");
        }

        @Test
        @DisplayName("同形状同原因的回归聚合成一条，带次数")
        void regressionsAggregated() {
            var report = ImpactAnalysis.analyze(
                    load(GOOD), load(MISSING_CARDINALITY),
                    List.of(s("revenue", "customers.region"),
                            s("revenue", "customers.region"),
                            s("revenue", "customers.region")),
                    SqlDialect.POSTGRESQL);

            assertThat(report.regressions())
                    .as("三条同形状的查询只该有一条报告")
                    .hasSize(1);
            assertThat(report.regressions().get(0).count()).isEqualTo(3);
            assertThat(report.regressionQueries()).isEqualTo(3);
        }

        @Test
        @DisplayName("不同形状的回归分别报")
        void differentShapesSeparate() {
            var report = ImpactAnalysis.analyze(
                    load(GOOD), load(MISSING_CARDINALITY),
                    List.of(s("revenue", "customers.region"),
                            s("broken_metric", "customers.region")),
                    SqlDialect.POSTGRESQL);

            assertThat(report.regressions()).hasSize(2);
        }

        @Test
        @DisplayName("不受影响的查询不算回归")
        void unaffectedQueriesIgnored() {
            var report = ImpactAnalysis.analyze(
                    load(GOOD), load(MISSING_CARDINALITY),
                    // 不按 customers.region 分组 → 不走那条关系 → 不受影响
                    List.of(s("revenue", "")),
                    SqlDialect.POSTGRESQL);

            assertThat(report.hasRegressions()).isFalse();
            assertThat(report.unchanged()).isEqualTo(1);
        }

        @Test
        @DisplayName("关联外的查询次数排序：影响大的在前")
        void sortedByCount() {
            var report = ImpactAnalysis.analyze(
                    load(GOOD), load(MISSING_CARDINALITY),
                    List.of(s("revenue", "customers.region"),
                            s("broken_metric", "customers.region"),
                            s("broken_metric", "customers.region")),
                    SqlDialect.POSTGRESQL);

            assertThat(report.regressions().get(0).count())
                    .as("出现两次的排前面")
                    .isEqualTo(2);
        }
    }

    @Nested
    @DisplayName("修复检测")
    class Fixes {

        @Test
        @DisplayName("补上基数 → 原本被拒的查询变成可查")
        void addingCardinalityIsAFix() {
            // 审计里记的必须是「被拒」—— 那才是当时的真实结果。
            // 记成 COMPILED 的话，与旧版本重编的结果不一致，样本会被跳过
            // （SampleValidity 那组验的正是这个行为）。
            var rejectedSample = new ImpactAnalysis.Sample(
                    List.of("revenue"), List.of("customers.region"), "REJECTED");

            var report = ImpactAnalysis.analyze(
                    load(MISSING_CARDINALITY), load(GOOD),
                    List.of(rejectedSample),
                    SqlDialect.POSTGRESQL);

            assertThat(report.skipped())
                    .as("样本不该被跳过（旧模型拒 + 审计记 REJECTED，两者一致）")
                    .isZero();
            assertThat(report.fixes()).hasSize(1);
            assertThat(report.fixQueries()).isEqualTo(1);
            assertThat(report.hasRegressions()).isFalse();
        }
    }

    @Nested
    @DisplayName("样本有效性")
    class SampleValidity {

        @Test
        @DisplayName("旧版本结果与审计不一致的样本被跳过")
        void staleSamplesSkipped() {
            // 审计说「被拒」，但用当前的旧版本重编是「能查」——
            // 说明配置在那之后变过，这条样本不再代表现在的行为
            var stale = new ImpactAnalysis.Sample(
                    List.of("revenue"), List.of("customers.region"), "REJECTED");

            var report = ImpactAnalysis.analyze(
                    load(GOOD), load(MISSING_CARDINALITY),
                    List.of(stale), SqlDialect.POSTGRESQL);

            assertThat(report.skipped()).isEqualTo(1);
            assertThat(report.hasRegressions())
                    .as("跳过的样本不参与回归判定 —— 否则会误报")
                    .isFalse();
        }

        @Test
        @DisplayName("没有旧版本时不跳过任何样本 —— 首次发布")
        void noOldModelMeansNoSkip() {
            var report = ImpactAnalysis.analyze(
                    null, load(GOOD),
                    List.of(s("revenue", "customers.region")),
                    SqlDialect.POSTGRESQL);

            assertThat(report.skipped()).isZero();
        }

        @Test
        @DisplayName("没有指标的样本忽略")
        void emptyMetricsIgnored() {
            var report = ImpactAnalysis.analyze(
                    load(GOOD), load(GOOD),
                    List.of(new ImpactAnalysis.Sample(List.of(), List.of(), "COMPILED")),
                    SqlDialect.POSTGRESQL);

            assertThat(report.regressions()).isEmpty();
            assertThat(report.fixes()).isEmpty();
        }
    }

    @Nested
    @DisplayName("不变")
    class NoChange {

        @Test
        @DisplayName("同样的模型 → 全部不变")
        void identicalModelsNoChange() {
            var report = ImpactAnalysis.analyze(
                    load(GOOD), load(GOOD),
                    List.of(s("revenue", "customers.region"),
                            s("revenue", "")),
                    SqlDialect.POSTGRESQL);

            assertThat(report.hasRegressions()).isFalse();
            assertThat(report.fixes()).isEmpty();
            assertThat(report.unchanged()).isEqualTo(2);
        }
    }

    @Nested
    @DisplayName("次数保真")
    class Counts {

        @Test
        @DisplayName("样本带次数时，回归次数是加权和")
        void regressionCountWeighted() {
            // 一条样本代表 5 次真实查询 —— 影响面必须说「5 次」而不是「1 次」
            var sample = new ImpactAnalysis.Sample(
                    List.of("revenue"), List.of("customers.region"), "COMPILED", 5);

            var report = ImpactAnalysis.analyze(
                    load(GOOD), load(MISSING_CARDINALITY),
                    List.of(sample), SqlDialect.POSTGRESQL);

            assertThat(report.regressions().get(0).count()).isEqualTo(5);
            assertThat(report.regressionQueries()).isEqualTo(5);
        }

        @Test
        @DisplayName("samples 是查询次数，不是形状数")
        void samplesIsQueryCount() {
            var report = ImpactAnalysis.analyze(
                    load(GOOD), load(GOOD),
                    List.of(new ImpactAnalysis.Sample(
                                    List.of("revenue"), List.of("customers.region"), "COMPILED", 3),
                            new ImpactAnalysis.Sample(
                                    List.of("revenue"), List.of(), "COMPILED", 7)),
                    SqlDialect.POSTGRESQL);

            assertThat(report.samples())
                    .as("3 + 7 条查询，不是 2 种形状")
                    .isEqualTo(10);
            assertThat(report.unchanged()).isEqualTo(10);
        }

        @Test
        @DisplayName("次数下限是 1 —— 0 或负数说明审计数据有问题")
        void countFloor() {
            var s = new ImpactAnalysis.Sample(
                    List.of("revenue"), List.of(), "COMPILED", 0);
            assertThat(s.count()).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("查询形状")
    class Shape {

        @Test
        @DisplayName("指标与维度相同即同形状")
        void sameShape() {
            var a = s("revenue", "customers.region");
            var b = s("revenue", "customers.region");

            assertThat(a.shape()).isEqualTo(b.shape());
        }

        @Test
        @DisplayName("维度不同即不同形状")
        void differentShape() {
            assertThat(s("revenue", "customers.region").shape())
                    .isNotEqualTo(s("revenue", "").shape());
        }
    }
}
