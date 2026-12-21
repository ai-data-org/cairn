package com.liusongbo.cairn.spec.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 表达式检测的测试。
 *
 * <p>这个类回答的是「这条指标读了哪张表、能不能跨粒度合并」——
 * 分治聚合与不可加判定都依赖它。判错方向的后果是保守（多走一次 CTE），
 * 所以测试重点放在「不要漏认」而不是「不要多认」。
 */
@DisplayName("表达式检测")
class ExpressionInspectorTest {

    @Nested
    @DisplayName("聚合内引用")
    class InsideAggregate {

        @Test
        @DisplayName("引用在聚合函数里才算被聚合")
        void insideAggregate() {
            assertThat(ExpressionInspector.appearsInsideAggregate(
                    "SUM(store_sales.amount)", "store_sales.")).isTrue();
            assertThat(ExpressionInspector.appearsInsideAggregate(
                    "COUNT(DISTINCT customer.id)", "customer.")).isTrue();
        }

        @Test
        @DisplayName("除法两侧的聚合各自成立")
        void bothSidesOfDivision() {
            String sql = "SUM(a.x) / COUNT(b.y)";
            assertThat(ExpressionInspector.appearsInsideAggregate(sql, "a.")).isTrue();
            assertThat(ExpressionInspector.appearsInsideAggregate(sql, "b.")).isTrue();
        }

        @Test
        @DisplayName("只在窗口函数 PARTITION BY 里出现的不算被聚合")
        void partitionByIsNotAggregate() {
            String sql = "RANK() OVER (PARTITION BY store.id ORDER BY SUM(sales.x))";
            assertThat(ExpressionInspector.appearsInsideAggregate(sql, "store."))
                    .as("store 只是分组依据,不是聚合来源")
                    .isFalse();
            assertThat(ExpressionInspector.appearsInsideAggregate(sql, "sales."))
                    .as("sales 才是被聚合的")
                    .isTrue();
        }

        @Test
        @DisplayName("嵌套括号要正确配对,别把邻居算进来")
        void nestedParens() {
            assertThat(ExpressionInspector.appearsInsideAggregate(
                    "SUM(COALESCE(a.x, 0))", "a.")).isTrue();
            assertThat(ExpressionInspector.appearsInsideAggregate(
                    "SUM(b.y) + a.z", "a."))
                    .as("a.z 在 SUM 括号之外")
                    .isFalse();
        }

        @Test
        @DisplayName("大小写不敏感")
        void caseInsensitive() {
            assertThat(ExpressionInspector.appearsInsideAggregate(
                    "sum(sales.amount)", "sales.")).isTrue();
            assertThat(ExpressionInspector.appearsInsideAggregate(
                    "Count(*)", "x.")).isFalse();
        }

        @Test
        @DisplayName("AGG(...) 也认作聚合 —— Ossie 用它求 dataset-scoped 指标")
        void aggFunction() {
            assertThat(ExpressionInspector.appearsInsideAggregate(
                    "AGG(orders.total)", "orders.")).isTrue();
        }

        @Test
        @DisplayName("空表达式不抛异常")
        void nullSafe() {
            assertThat(ExpressionInspector.appearsInsideAggregate(null, "a.")).isFalse();
            assertThat(ExpressionInspector.appearsInsideAggregate("", "a.")).isFalse();
            assertThat(ExpressionInspector.appearsInsideAggregate("SUM(x)", "")).isFalse();
        }
    }

    @Nested
    @DisplayName("被引用的数据集")
    class ReferencedDatasets {

        @Test
        @DisplayName("只认带点的限定引用,不误匹配前缀相同的表名")
        void qualifiedOnly() {
            var known = Set.of("store", "store_sales", "customer");
            var found = ExpressionInspector.referencedDatasets(
                    "SUM(store_sales.amount)", known);

            assertThat(found)
                    .as("store 是 store_sales 的前缀,不能误认")
                    .containsExactly("store_sales");
        }

        @Test
        @DisplayName("多个数据集都能认出来")
        void multiple() {
            var known = Set.of("orders", "items", "customers");
            var found = ExpressionInspector.referencedDatasets(
                    "SUM(orders.amount) / COUNT(DISTINCT customers.id)", known);

            assertThat(found).containsExactlyInAnyOrder("orders", "customers");
        }

        @Test
        @DisplayName("没有限定引用时返回空集")
        void none() {
            assertThat(ExpressionInspector.referencedDatasets("SUM(amount)", Set.of("orders")))
                    .isEmpty();
        }
    }

    @Nested
    @DisplayName("可加性判定")
    class Additivity {

        @Test
        @DisplayName("SUM 是可加的")
        void sumIsAdditive() {
            assertThat(ExpressionInspector.isNonAdditive("SUM(amount)")).isFalse();
            assertThat(ExpressionInspector.isNonAdditive("COUNT(*)")).isFalse();
        }

        @Test
        @DisplayName("COUNT DISTINCT 不可加 —— 按天去重数加起来不等于总数")
        void countDistinctIsNot() {
            assertThat(ExpressionInspector.isNonAdditive("COUNT(DISTINCT user_id)")).isTrue();
            assertThat(ExpressionInspector.isNonAdditive("count( distinct user_id )")).isTrue();
        }

        @Test
        @DisplayName("MEDIAN 与分位数不可加")
        void percentileIsNot() {
            assertThat(ExpressionInspector.isNonAdditive("MEDIAN(amount)")).isTrue();
            assertThat(ExpressionInspector.isNonAdditive(
                    "PERCENTILE_CONT(0.9) WITHIN GROUP (ORDER BY amount)")).isTrue();
        }

        @Test
        @DisplayName("标准差与方差不可加")
        void varianceIsNot() {
            assertThat(ExpressionInspector.isNonAdditive("STDDEV(amount)")).isTrue();
            assertThat(ExpressionInspector.isNonAdditive("VARIANCE(amount)")).isTrue();
        }

        @Test
        @DisplayName("SUM 里包着不可加函数时,整体仍判不可加")
        void nestedNonAdditive() {
            assertThat(ExpressionInspector.isNonAdditive(
                    "SUM(MEDIAN(amount))")).isTrue();
        }
    }
}
