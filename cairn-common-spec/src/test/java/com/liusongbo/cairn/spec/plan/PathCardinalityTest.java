package com.liusongbo.cairn.spec.plan;

import com.liusongbo.cairn.spec.model.Cardinality;
import com.liusongbo.cairn.spec.model.Field;
import com.liusongbo.cairn.spec.model.JoinGraph;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 基数判定的测试。
 *
 * <p>这个文件存在的意义不是「测试覆盖率」，而是把 ADR-0001 的承诺钉死：
 * <b>证明不了放大的路径，一律判为可能放大。</b>
 * 任何把 {@link PathCardinality#mayExpand()} 改宽松的重构，都会让这里的断言变红。
 */
@DisplayName("基数判定")
class PathCardinalityTest {

    @Nested
    @DisplayName("单条边")
    class SingleEdge {

        @Test
        @DisplayName("多对一：可证明不放大")
        void manyToOne_isProvenNotExpanding() {
            var p = PathCardinality.single("orders", "customers", Cardinality.MANY_TO_ONE);

            assertThat(p.mayExpand()).isFalse();
            assertThat(p.provenNotExpanding()).isTrue();
            assertThat(p.expandingEdges()).isEmpty();
        }

        @Test
        @DisplayName("一对多：可能放大")
        void oneToMany_mayExpand() {
            var p = PathCardinality.single("customers", "orders", Cardinality.ONE_TO_MANY);

            assertThat(p.mayExpand()).isTrue();
            assertThat(p.provenNotExpanding()).isFalse();
            assertThat(p.expandingEdges()).hasSize(1);
        }

        @Test
        @DisplayName("一对一：可证明不放大")
        void oneToOne_isProvenNotExpanding() {
            var p = PathCardinality.single("a", "b", Cardinality.ONE_TO_ONE);

            assertThat(p.mayExpand()).isFalse();
            assertThat(p.provenNotExpanding()).isTrue();
        }

        @Test
        @DisplayName("未声明基数：视为可能放大 —— 这是 ADR-0001 的核心")
        void unknown_isTreatedAsExpanding() {
            var p = PathCardinality.single("a", "b", Cardinality.UNKNOWN);

            assertThat(p.mayExpand())
                    .as("缺基数不能因为「不知道」就放过")
                    .isTrue();
            assertThat(p.provenNotExpanding())
                    .as("未声明永远不能被证明为安全")
                    .isFalse();
        }
    }

    @Nested
    @DisplayName("路径拼接")
    class PathComposition {

        @Test
        @DisplayName("两条多对一边：仍可证明不放大")
        void chainedManyToOne_staysSafe() {
            var a = PathCardinality.single("items", "orders", Cardinality.MANY_TO_ONE);
            var b = PathCardinality.single("orders", "customers", Cardinality.MANY_TO_ONE);

            var whole = a.then(b);

            assertThat(whole.mayExpand()).isFalse();
            assertThat(whole.datasets()).containsExactly("items", "orders", "customers");
        }

        @Test
        @DisplayName("安全边 + 一对多边：整条路径可能放大")
        void safeThenExpanding_mayExpand() {
            var a = PathCardinality.single("orders", "customers", Cardinality.MANY_TO_ONE);
            var b = PathCardinality.single("customers", "regions", Cardinality.ONE_TO_MANY);

            var whole = a.then(b);

            assertThat(whole.mayExpand()).isTrue();
            assertThat(whole.expandingEdges())
                    .extracting(PathCardinality.Edge::from)
                    .containsExactly("customers");
        }

        @Test
        @DisplayName("路径不相接时抛异常，而不是猜一个拼接方式")
        void disconnectedPaths_throw() {
            var a = PathCardinality.single("a", "b", Cardinality.MANY_TO_ONE);
            var b = PathCardinality.single("c", "d", Cardinality.MANY_TO_ONE);

            org.assertj.core.api.Assertions.assertThatThrownBy(() -> a.then(b))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("路径不相接");
        }

        @Test
        @DisplayName("空路径视为可证明安全 —— 单表查询没有 join，不会放大")
        void emptyPath_isSafe() {
            assertThat(PathCardinality.of(List.of()).mayExpand()).isFalse();
            assertThat(PathCardinality.of(List.of()).provenNotExpanding()).isTrue();
        }
    }

    @Nested
    @DisplayName("反向")
    class Reversal {

        @Test
        @DisplayName("多对一反向即一对多")
        void reversingManyToOneBecomesOneToMany() {
            assertThat(Cardinality.MANY_TO_ONE.reversed()).isEqualTo(Cardinality.ONE_TO_MANY);
            assertThat(Cardinality.ONE_TO_MANY.reversed()).isEqualTo(Cardinality.MANY_TO_ONE);
            assertThat(Cardinality.ONE_TO_ONE.reversed()).isEqualTo(Cardinality.ONE_TO_ONE);
        }

        @Test
        @DisplayName("未声明反向之后仍是未声明 —— 不知道不会变成知道")
        void reversingUnknownStaysUnknown() {
            assertThat(Cardinality.UNKNOWN.reversed()).isEqualTo(Cardinality.UNKNOWN);
        }
    }

    @Nested
    @DisplayName("关系图遍历")
    class GraphTraversal {

        private JoinGraph graph() {
            // customers (1) ← orders (多) ← order_items (多)
            var toCustomer = new com.liusongbo.cairn.spec.model.Relationship(
                    "order_to_customer", "orders", "customers",
                    List.of("customer_id"), List.of("id"), Cardinality.MANY_TO_ONE);
            var toOrder = new com.liusongbo.cairn.spec.model.Relationship(
                    "item_to_order", "order_items", "orders",
                    List.of("order_id"), List.of("id"), Cardinality.MANY_TO_ONE);
            return JoinGraph.of(List.of(toCustomer, toOrder));
        }

        @Test
        @DisplayName("items → customers 有一条路径，且可证明不放大")
        void itemsToCustomers_isSafe() {
            var paths = graph().simplePaths("order_items", "customers", 100);

            assertThat(paths).hasSize(1);
            assertThat(paths.get(0).mayExpand()).isFalse();
        }

        @Test
        @DisplayName("customers → items 反向走，会放大")
        void customersToItems_expands() {
            var paths = graph().simplePaths("customers", "order_items", 100);

            assertThat(paths).hasSize(1);
            assertThat(paths.get(0).mayExpand())
                    .as("从「一」侧往「多」侧走必然放大")
                    .isTrue();
        }

        @Test
        @DisplayName("不连通的点没有路径")
        void disconnected_hasNoPath() {
            assertThat(graph().simplePaths("order_items", "ghost", 100)).isEmpty();
        }
    }

    @Nested
    @DisplayName("字段类型")
    class FieldTypes {

        @Test
        @DisplayName("数值类型可聚合，时间类型可截断，其余都不行")
        void logicalTypePredicates() {
            assertThat(Field.LogicalType.DECIMAL.isNumeric()).isTrue();
            assertThat(Field.LogicalType.DATE.isTemporal()).isTrue();
            assertThat(Field.LogicalType.STRING.isNumeric()).isFalse();
            assertThat(Field.LogicalType.UNKNOWN.isNumeric()).isFalse();
            assertThat(Field.LogicalType.UNKNOWN.isTemporal()).isFalse();
        }
    }
}
