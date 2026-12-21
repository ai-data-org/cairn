package com.liusongbo.cairn.spec.tool;

import com.liusongbo.cairn.spec.ossie.OssieLoader;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 血缘：正向「指标读了什么」，反向「改这个影响谁」。
 *
 * <h2>这组测试守的是一条链</h2>
 *
 * <p>血缘的价值全在**准确**：多了假依赖会让人做无用排查，
 * 少了真依赖会让人改完漏回归。所以重点测边界：
 * 名字前缀不能误匹配、同表同列不能算两次、只用于 join 的字段不能报「无影响」。
 */
@DisplayName("血缘")
class LineageTest {

    private static final String MODEL = """
            version: "0.3.0.dev0"
            name: lin
            datasets:
              - name: orders
                source: dw.orders
                primary_key: [order_id]
                fields:
                  - name: order_id
                    expression: {sql: order_id}
                  - name: customer_id
                    expression: {sql: customer_id}
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
                  - name: amount_total
                    expression: {sql: amount_total}
                    datatype: Decimal
                metrics:
                  - name: revenue
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
                  - name: gross
                    expression: {sql: SUM(amount_total)}
                    datatype: Decimal
              - name: customers
                source: dw.customers
                primary_key: [customer_id]
                fields:
                  - name: customer_id
                    expression: {sql: customer_id}
                  - name: region
                    expression: {sql: region}
                    datatype: String
              - name: order_items
                source: dw.order_items
                primary_key: [item_id]
                fields:
                  - name: item_id
                    expression: {sql: item_id}
                  - name: order_id
                    expression: {sql: order_id}
                  - name: quantity
                    expression: {sql: quantity}
                    datatype: Integer
                  - name: unit_price
                    expression: {sql: unit_price}
                    datatype: Decimal
                metrics:
                  - name: margin
                    expression: {sql: SUM(quantity * unit_price)}
                    datatype: Decimal
            metrics:
              - name: cross_total
                expression: {sql: SUM(orders.amount) - SUM(order_items.quantity)}
                datatype: Decimal
            relationships:
              - name: items_to_orders
                from: order_items
                to: orders
                from_columns: [order_id]
                to_columns: [order_id]
                cardinality: MANY_TO_ONE
              - name: orders_to_customers
                from: orders
                to: customers
                from_columns: [customer_id]
                to_columns: [customer_id]
                cardinality: MANY_TO_ONE
            """;

    private com.liusongbo.cairn.spec.model.SemanticModel model;

    @BeforeEach
    void setUp() throws Exception {
        model = OssieLoader.load(new ByteArrayInputStream(
                MODEL.getBytes(StandardCharsets.UTF_8)), "<lin>");
    }

    @Nested
    @DisplayName("正向：指标读了什么")
    class Forward {

        @Test
        @DisplayName("单字段指标：只报它读的那一列")
        void singleField() {
            var t = Lineage.lineageOf(model, "revenue");

            assertThat(t.datasets()).containsExactly("orders");
            assertThat(t.fields()).containsExactly("orders.amount");
            assertThat(t.physical()).containsExactly("dw.orders");
        }

        @Test
        @DisplayName("**名字前缀不能误报**：amount 不能把 amount_total 算进来")
        void noPrefixFalsePositive() {
            var t = Lineage.lineageOf(model, "gross");

            assertThat(t.fields())
                    .as("gross 只用 amount_total；多报 amount 会让人去回归一个无关指标")
                    .containsExactly("orders.amount_total");
        }

        @Test
        @DisplayName("多字段指标：都报出来")
        void multiField() {
            var t = Lineage.lineageOf(model, "margin");

            assertThat(t.fields())
                    .containsExactlyInAnyOrder("order_items.quantity", "order_items.unit_price");
        }

        @Test
        @DisplayName("model-scoped 跨表指标：两张表都报")
        void crossDataset() {
            var t = Lineage.lineageOf(model, "cross_total");

            assertThat(t.datasets())
                    .containsExactlyInAnyOrder("orders", "order_items");
            assertThat(t.physical())
                    .containsExactlyInAnyOrder("dw.orders", "dw.order_items");
            assertThat(t.fields()).contains("orders.amount", "order_items.quantity");
        }

        @Test
        @DisplayName("未知指标抛异常，不返回空血缘")
        void unknownMetric() {
            assertThatThrownBy(() -> Lineage.lineageOf(model, "ghost"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("ghost");
        }
    }

    @Nested
    @DisplayName("反向：改这个影响谁")
    class Backward {

        @Test
        @DisplayName("改字段 → 受影响的指标")
        void fieldImpact() {
            var r = Lineage.impactOfField(model, "orders.amount");

            assertThat(r.metrics()).containsExactlyInAnyOrder("revenue", "cross_total");
        }

        @Test
        @DisplayName("**只用于 join 的字段不能报「无影响」**")
        void joinOnlyFieldReportsRelationship() {
            // customer_id 不出现在任何指标表达式里，但决定了 join 能不能成立。
            // 只说「没有影响」会让用户以为血缘漏了这个字段。
            var r = Lineage.impactOfField(model, "orders.customer_id");

            assertThat(r.metrics()).isEmpty();
            assertThat(r.relationships())
                    .as("它影响 orders_to_customers")
                    .containsExactly("orders_to_customers");
            assertThat(r.noImpact()).isFalse();
        }

        @Test
        @DisplayName("关系名去重：不出现 :reversed 也不重复")
        void noReversedDuplicates() {
            var r = Lineage.impactOfField(model, "orders.customer_id");

            assertThat(r.relationships())
                    .allSatisfy(n -> assertThat(n).doesNotContain(":reversed"));
            assertThat(r.relationships()).hasSize(1);
        }

        @Test
        @DisplayName("真没被用到 → noImpact")
        void trulyUnused() {
            var r = Lineage.impactOfField(model, "customers.region");

            assertThat(r.metrics()).isEmpty();
            assertThat(r.relationships()).isEmpty();
            assertThat(r.noImpact()).isTrue();
        }

        @Test
        @DisplayName("未知字段 → 空结果，不抛异常")
        void unknownField() {
            var r = Lineage.impactOfField(model, "orders.ghost");

            assertThat(r.noImpact()).isTrue();
        }

        @Test
        @DisplayName("改整张表 → 所有读它的指标")
        void datasetImpact() {
            assertThat(Lineage.impactOfDataset(model, "order_items", null))
                    .containsExactlyInAnyOrder("margin", "cross_total");
        }
    }

    @Nested
    @DisplayName("整张图")
    class Graph {

        @Test
        @DisplayName("四层节点都在，且每条边两端都有节点")
        void graphConsistency() {
            var g = Lineage.graph(model);

            assertThat(g.nodes()).extracting(Lineage.Node::layer)
                    .contains(Lineage.Layer.PHYSICAL, Lineage.Layer.DATASET,
                            Lineage.Layer.FIELD, Lineage.Layer.METRIC);

            var ids = g.nodes().stream().map(Lineage.Node::id).toList();
            assertThat(g.edges())
                    .as("边指向不存在的节点 = 图画不出来")
                    .allSatisfy(e -> {
                        assertThat(ids).contains(e.from());
                        assertThat(ids).contains(e.to());
                    });
        }

        @Test
        @DisplayName("物理表与 dataset 之间有 SOURCED_FROM 边")
        void physicalToDataset() {
            var g = Lineage.graph(model);

            assertThat(g.edges()).anySatisfy(e -> {
                assertThat(e.kind()).isEqualTo(Lineage.EdgeKind.SOURCED_FROM);
                assertThat(e.to()).isEqualTo("dataset:orders");
            });
        }
    }
}
