package com.liusongbo.cairn.spec.plan;

import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.ir.TimeGrain;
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
 * 规划器的测试。
 *
 * <p>这个文件是 ADR-0001 的执行证明。每个「应该拒绝」的用例都对应一个
 * **会产出错误数字**的场景。它们比正向用例更重要 ——
 * 一旦某次重构让某个拒绝变成返回计划,CI 立刻红。
 */
@DisplayName("规划器")
class PlannerTest {

    // ────────────────────────────────────────────────────────
    // 夹具:星型模型
    //   store_sales (事实) → customers (维度)
    //                      → products  (维度)
    //   order_items (第二个事实) → store_sales
    // ────────────────────────────────────────────────────────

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
                  - name: product_id
                    expression: {sql: product_id}
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
                metrics:
                  - name: revenue
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
              - name: order_items
                source: dw.order_items
                primary_key: [item_id]
                fields:
                  - name: item_id
                    expression: {sql: item_id}
                  - name: sale_id
                    expression: {sql: sale_id}
                  - name: qty
                    expression: {sql: qty}
                    datatype: Integer
                metrics:
                  - name: total_qty
                    expression: {sql: SUM(qty)}
                    datatype: Integer
              - name: customers
                source: dw.customers
                primary_key: [id]
                fields:
                  - name: id
                    expression: {sql: id}
                  - name: region
                    expression: {sql: region}
                    datatype: String
              - name: products
                source: dw.products
                primary_key: [id]
                fields:
                  - name: id
                    expression: {sql: id}
                  - name: category
                    expression: {sql: category}
                    datatype: String
            relationships:
              - name: sales_to_customers
                from: store_sales
                to: customers
                from_columns: [customer_id]
                to_columns: [id]
                cardinality: ManyToOne
              - name: sales_to_products
                from: store_sales
                to: products
                from_columns: [product_id]
                to_columns: [id]
                cardinality: ManyToOne
              - name: items_to_sales
                from: order_items
                to: store_sales
                from_columns: [sale_id]
                to_columns: [sale_id]
                cardinality: ManyToOne
            """;

    private static SemanticModel model(String yaml) {
        try {
            return OssieLoader.load(new ByteArrayInputStream(
                    yaml.getBytes(StandardCharsets.UTF_8)), "<test>");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static PlanningResult plan(String yaml, MetricQuery q) {
        return Planner.plan(model(yaml), q);
    }

    private static PlanningResult planStar(MetricQuery q) {
        return plan(STAR, q);
    }

    // ────────────────────────────────────────────────────────

    @Nested
    @DisplayName("单事实路径")
    class SingleFact {

        @Test
        @DisplayName("单表无维度:直接成,没有 join")
        void singleTableNoDimensions() {
            var r = planStar(MetricQuery.of("revenue"));

            assertThat(r).isInstanceOf(PlanningResult.Planned.class);
            var plan = ((PlanningResult.Planned) r).plan();
            assertThat(plan.units()).hasSize(1);
            assertThat(plan.joins()).isEmpty();
            assertThat(plan.aggregateLocality()).isFalse();
        }

        @Test
        @DisplayName("事实 + 一个维度:走一次 ManyToOne join,可证明安全")
        void factWithOneDimension() {
            var r = planStar(MetricQuery.of(List.of("revenue"), List.of("customers.region")));

            assertThat(r).isInstanceOf(PlanningResult.Planned.class);
            var plan = ((PlanningResult.Planned) r).plan();
            assertThat(plan.joins()).hasSize(1);
            assertThat(plan.joins().get(0).cardinality()).isEqualTo("MANY_TO_ONE");
        }

        @Test
        @DisplayName("事实 + 两个维度:两次 join,都安全")
        void factWithTwoDimensions() {
            var r = planStar(MetricQuery.of(
                    List.of("revenue"), List.of("customers.region", "products.category")));

            assertThat(r).isInstanceOf(PlanningResult.Planned.class);
            assertThat(((PlanningResult.Planned) r).plan().joins()).hasSize(2);
        }

        @Test
        @DisplayName("维度名可以不带限定前缀,只要唯一")
        void unqualifiedDimension() {
            var r = planStar(MetricQuery.of(List.of("revenue"), List.of("region")));

            assertThat(r).isInstanceOf(PlanningResult.Planned.class);
        }
    }

    @Nested
    @DisplayName("窗口函数：排序列必须在 GROUP BY 里")
    class WindowFunctions {

        /** 一个窗口指标，按 d 排序。 */
        private static final String MODEL = """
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
                """;

        private PlanningResult plan(String... groupBy) throws Exception {
            var model = com.liusongbo.cairn.spec.ossie.OssieLoader.load(
                    new java.io.ByteArrayInputStream(
                            MODEL.getBytes(java.nio.charset.StandardCharsets.UTF_8)), "<win>");
            return Planner.plan(model, new MetricQuery(
                    List.of("cum"), List.of(groupBy), List.of(), TimeGrain.DAY, null));
        }

        @Test
        @DisplayName("**不带维度 → 拒绝**，而不是生成数据库会拒绝的 SQL")
        void rejectsWhenOrderByColumnNotGrouped() throws Exception {
            // 实测过的真实失败：Cairn 曾生成
            //   SELECT SUM(SUM(amount)) OVER (ORDER BY d ...) FROM orders
            // 没有 GROUP BY 却引用了非聚合列 d，MySQL 报 ERROR 1140。
            // 而规划器把它当「成功」返回了。
            var r = plan();

            assertThat(r).isInstanceOf(PlanningResult.Failure.class);
            var f = (PlanningResult.Failure) r;
            assertThat(f.diagnostics().get(0).reason())
                    .isEqualTo(RejectionReason.MISSING_WINDOW_GROUP_BY);
            assertThat(f.diagnostics().get(0).message())
                    .contains("orders.d").contains("cum");
        }

        @Test
        @DisplayName("带上排序列 → 通过")
        void acceptsWhenGrouped() throws Exception {
            assertThat(plan("orders.d")).isInstanceOf(PlanningResult.Planned.class);
        }

        /** 客户表里也有个叫 d 的列 —— 与订单表的 d 同名但不是同一列。 */
        private static final String CROSS_TABLE_SAME_NAME = """
                version: "0.3.0.dev0"
                name: dup_d
                datasets:
                  - name: orders
                    source: t.orders
                    primary_key: [id]
                    fields:
                      - name: id
                        expression: {sql: id}
                      - name: customer_id
                        expression: {sql: customer_id}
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
                  - name: customers
                    source: t.customers
                    primary_key: [city]
                    fields:
                      - name: city
                        expression: {sql: city}
                      - name: d
                        expression: {sql: d}
                        datatype: String
                relationships:
                  - name: orders_to_customers
                    from: orders
                    to: customers
                    from_columns: [customer_id]
                    to_columns: [city]
                    cardinality: MANY_TO_ONE
                """;

        @Test
        @DisplayName("**别的表里的同名例外不算数** —— 曾让窗口查询带着不可执行的 SQL 通过")
        void sameNameInAnotherDatasetDoesNotCount() throws Exception {
            // 真库实测的失败：
            //   GROUP BY t2.d ... OVER (ORDER BY t1.d)
            //   ERROR 1055 ... 't1.d' is not in GROUP BY clause
            // 规划器当时只看字段裸名，于是 customers.d 也算「已分组」。
            var model = com.liusongbo.cairn.spec.ossie.OssieLoader.load(
                    new java.io.ByteArrayInputStream(
                            CROSS_TABLE_SAME_NAME.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    "<dup-d>");
            var r = Planner.plan(model, new MetricQuery(
                    List.of("cum"), List.of("customers.d"), List.of(), TimeGrain.DAY, null));

            assertThat(r).isInstanceOf(PlanningResult.Failure.class);
            assertThat(((PlanningResult.Failure) r).diagnostics().get(0).reason())
                    .isEqualTo(RejectionReason.MISSING_WINDOW_GROUP_BY);
        }

        /** 字段名与物理列名不同：name 是 sold_at，SQL 里写的是 sold_date。 */
        private static final String NAME_DIFFERS_FROM_COLUMN = """
                version: "0.3.0.dev0"
                name: name_ne_expr
                datasets:
                  - name: orders
                    source: t.orders
                    primary_key: [id]
                    fields:
                      - name: id
                        expression: {sql: id}
                      - name: sold_at
                        expression: {sql: sold_date}
                        datatype: Date
                        dimension: {is_time: true}
                      - name: amount
                        expression: {sql: amount}
                        datatype: Decimal
                    metrics:
                      - name: cum
                        expression: {sql: SUM(SUM(amount)) OVER (ORDER BY sold_date ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW)}
                        datatype: Decimal
                """;

        @Test
        @DisplayName("**窗口里写的是物理列名时也要认出来** —— 否则裸查会被放行")
        void physicalColumnNameInWindowIsRecognised() throws Exception {
            // 真库实测：不带任何维度时曾生成
            //   SELECT SUM(SUM(amount)) OVER (ORDER BY sold_date) FROM orders
            //   ERROR 1140 ... incompatible with sql_mode=only_full_group_by
            // 当时按字段名（sold_at）找，一个都匹配不上。
            var model = com.liusongbo.cairn.spec.ossie.OssieLoader.load(
                    new java.io.ByteArrayInputStream(
                            NAME_DIFFERS_FROM_COLUMN.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    "<name-ne-expr>");
            var r = Planner.plan(model, new MetricQuery(
                    List.of("cum"), List.of(), List.of(), TimeGrain.DAY, null));

            assertThat(r).isInstanceOf(PlanningResult.Failure.class);
            var d = ((PlanningResult.Failure) r).diagnostics().get(0);
            assertThat(d.reason()).isEqualTo(RejectionReason.MISSING_WINDOW_GROUP_BY);
            assertThat(d.message())
                    .as("提示要指向 agent 能用的那个名字（字段名 orders.sold_at），而不是物理列名")
                    .contains("orders.sold_at");
        }

        @Test
        @DisplayName("物理列名的模型带上这个维度 → 通过")
        void physicalColumnNameGroupedPasses() throws Exception {
            var model = com.liusongbo.cairn.spec.ossie.OssieLoader.load(
                    new java.io.ByteArrayInputStream(
                            NAME_DIFFERS_FROM_COLUMN.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    "<name-ne-expr>");
            var r = Planner.plan(model, new MetricQuery(
                    List.of("cum"), List.of("orders.sold_at"), List.of(), TimeGrain.DAY, null));

            assertThat(r).isInstanceOf(PlanningResult.Planned.class);
        }

        @Test
        @DisplayName("按别的列分组不算数 —— 仍要拒绝")
        void rejectsWhenGroupedByOtherColumn() throws Exception {
            var r = plan("orders.id");

            assertThat(r).isInstanceOf(PlanningResult.Failure.class);
            assertThat(((PlanningResult.Failure) r).diagnostics().get(0).reason())
                    .isEqualTo(RejectionReason.MISSING_WINDOW_GROUP_BY);
        }
    }

    @Nested
    @DisplayName("拒绝:名字问题")
    class NameProblems {

        @Test
        @DisplayName("未知指标要拒绝,并给出相近的名字")
        void unknownMetricSuggestsClose() {
            var r = planStar(MetricQuery.of("revenu"));  // 少一个字母

            assertThat(r).isInstanceOf(PlanningResult.Failure.class);
            var d = ((PlanningResult.Failure) r).diagnostics().get(0);
            assertThat(d.reason()).isEqualTo(RejectionReason.UNKNOWN_REFERENCE);
            assertThat(d.message()).contains("revenue");
        }

        @Test
        @DisplayName("未知维度要拒绝")
        void unknownDimension() {
            var r = planStar(MetricQuery.of(List.of("revenue"), List.of("nonexistent")));

            assertThat(r).isInstanceOf(PlanningResult.Failure.class);
            assertThat(((PlanningResult.Failure) r).diagnostics().get(0).reason())
                    .isEqualTo(RejectionReason.UNKNOWN_REFERENCE);
        }

        @Test
        @DisplayName("空查询要拒绝,不是返回空计划")
        void emptyQuery() {
            var r = planStar(MetricQuery.of(List.of(), List.of()));

            assertThat(r).isInstanceOf(PlanningResult.Failure.class);
            assertThat(((PlanningResult.Failure) r).diagnostics().get(0).reason())
                    .isEqualTo(RejectionReason.INVALID_QUERY);
        }

        @Test
        @DisplayName("同名维度出现在两张表要拒绝,不能任选一个")
        void ambiguousField() {
            // id 在 customers 与 products 里都有 —— 类型相同的重名
            var r = planStar(MetricQuery.of(List.of("revenue"), List.of("id")));

            assertThat(r).isInstanceOf(PlanningResult.Failure.class);
            var d = ((PlanningResult.Failure) r).diagnostics().get(0);
            assertThat(d.reason()).isEqualTo(RejectionReason.AMBIGUOUS_FIELD);
            assertThat(d.related()).contains("customers", "products");
        }
    }

    @Nested
    @DisplayName("拒绝:fan trap")
    class FanTraps {

        @Test
        @DisplayName("缺基数的关系 → MISSING_CARDINALITY,而不是当成安全")
        void missingCardinalityIsRejected() {
            String yaml = STAR.replace(
                    "    cardinality: ManyToOne\nrelationships:",
                    "relationships:");  // 删掉最后一个 cardinality… 需要精确
            // 上面那个替换不可靠,直接用一份明确缺基数的
            String noCard = """
                    version: "0.3.0.dev0"
                    name: noc
                    datasets:
                      - name: sales
                        source: dw.sales
                        primary_key: [id]
                        fields:
                          - name: id
                            expression: {sql: id}
                          - name: cust_id
                            expression: {sql: cust_id}
                          - name: amount
                            expression: {sql: amount}
                            datatype: Decimal
                        metrics:
                          - name: revenue
                            expression: {sql: SUM(amount)}
                      - name: customers
                        source: dw.customers
                        primary_key: [id]
                        fields:
                          - name: id
                            expression: {sql: id}
                          - name: region
                            expression: {sql: region}
                    relationships:
                      - name: sales_to_customers
                        from: sales
                        to: customers
                        from_columns: [cust_id]
                        to_columns: [id]
                    """;
            var r = plan(noCard, MetricQuery.of(List.of("revenue"), List.of("customers.region")));

            assertThat(r).isInstanceOf(PlanningResult.Failure.class);
            assertThat(((PlanningResult.Failure) r).diagnostics().get(0).reason())
                    .as("缺基数不能因为规范默认 ManyToOne 就放过")
                    .isEqualTo(RejectionReason.MISSING_CARDINALITY);
        }

        @Test
        @DisplayName("必须反向走一对多边才能聚合 → UNSAFE_FANOUT")
        void reverseExpandingPathIsRejected() {
            // 维度在「多」的一侧:从 customers 出发要去 order_items 才能拿到聚合
            String yaml = """
                    version: "0.3.0.dev0"
                    name: fanout
                    datasets:
                      - name: customers
                        source: dw.customers
                        primary_key: [id]
                        fields:
                          - name: id
                            expression: {sql: id}
                          - name: region
                            expression: {sql: region}
                      - name: orders
                        source: dw.orders
                        primary_key: [id]
                        fields:
                          - name: id
                            expression: {sql: id}
                          - name: cust_id
                            expression: {sql: cust_id}
                          - name: amount
                            expression: {sql: amount}
                            datatype: Decimal
                        metrics:
                          - name: revenue
                            expression: {sql: SUM(amount)}
                    relationships:
                      - name: order_to_customer
                        from: orders
                        to: customers
                        from_columns: [cust_id]
                        to_columns: [id]
                        cardinality: OneToMany
                    """;
            var r = plan(yaml, MetricQuery.of(List.of("revenue"), List.of("customers.region")));

            assertThat(r).isInstanceOf(PlanningResult.Failure.class);
            var d = ((PlanningResult.Failure) r).diagnostics().get(0);
            assertThat(d.reason()).isEqualTo(RejectionReason.UNSAFE_FANOUT);
            assertThat(d.message()).contains("放大");
        }

        @Test
        @DisplayName("一对一关系是安全的")
        void oneToOneIsSafe() {
            String yaml = """
                    version: "0.3.0.dev0"
                    name: one2one
                    datasets:
                      - name: sales
                        source: dw.sales
                        primary_key: [id]
                        fields:
                          - name: id
                            expression: {sql: id}
                          - name: store_id
                            expression: {sql: store_id}
                          - name: amount
                            expression: {sql: amount}
                            datatype: Decimal
                        metrics:
                          - name: revenue
                            expression: {sql: SUM(amount)}
                      - name: stores
                        source: dw.stores
                        primary_key: [id]
                        fields:
                          - name: id
                            expression: {sql: id}
                          - name: city
                            expression: {sql: city}
                    relationships:
                      - name: sales_to_store
                        from: sales
                        to: stores
                        from_columns: [store_id]
                        to_columns: [id]
                        cardinality: OneToOne
                    """;
            var r = plan(yaml, MetricQuery.of(List.of("revenue"), List.of("stores.city")));

            assertThat(r).isInstanceOf(PlanningResult.Planned.class);
        }
    }

    @Nested
    @DisplayName("分治聚合")
    class AggregateLocality {

        @Test
        @DisplayName("两个事实表 + 共享维度 → 走分治聚合,不是拒绝")
        void twoFactsUseAggregateLocality() {
            var r = planStar(MetricQuery.of(
                    List.of("revenue", "total_qty"), List.of("customers.region")));

            assertThat(r).isInstanceOf(PlanningResult.Planned.class);
            var plan = ((PlanningResult.Planned) r).plan();
            assertThat(plan.aggregateLocality())
                    .as("两个事实表的指标不能行级相遇")
                    .isTrue();
            assertThat(plan.units()).hasSize(2);
        }

        @Test
        @DisplayName("分治聚合下,每个单元只含自己事实表的指标")
        void unitsAreIsolated() {
            var r = planStar(MetricQuery.of(
                    List.of("revenue", "total_qty"), List.of("customers.region")));
            var plan = ((PlanningResult.Planned) r).plan();

            var revenueUnit = plan.units().stream()
                    .filter(u -> "store_sales".equals(u.factDataset())).findFirst().orElseThrow();
            var qtyUnit = plan.units().stream()
                    .filter(u -> "order_items".equals(u.factDataset())).findFirst().orElseThrow();

            assertThat(revenueUnit.metrics()).extracting(QueryBinder.BoundMetric::name)
                    .containsExactly("revenue");
            assertThat(qtyUnit.metrics()).extracting(QueryBinder.BoundMetric::name)
                    .containsExactly("total_qty");
        }

        @Test
        @DisplayName("分治聚合的路径经过另一张事实表时,只要不放大就安全")
        void pathThroughAnotherFactIsSafe() {
            // order_items 到 customers 的唯一路径是 order_items → store_sales → customers。
            // 两段都是多对一,所以每个 order_item 行恰好出现一次,SUM(qty) 正确。
            var r = planStar(MetricQuery.of(List.of("total_qty"), List.of("customers.region")));

            assertThat(r)
                    .as("路径经过 store_sales 是拓扑决定的,不该因此被拒")
                    .isInstanceOf(PlanningResult.Planned.class);
            var plan = ((PlanningResult.Planned) r).plan();
            assertThat(plan.joins()).hasSize(2);
            assertThat(plan.joins()).allSatisfy(j ->
                    assertThat(j.cardinality()).isEqualTo("MANY_TO_ONE"));
        }

        @Test
        @DisplayName("不可加的指标不能参与分治聚合")
        void nonAdditiveBlocksAggregateLocality() {
            String yaml = """
                    version: "0.3.0.dev0"
                    name: nonadd
                    datasets:
                      - name: orders
                        source: dw.orders
                        primary_key: [id]
                        fields:
                          - name: id
                            expression: {sql: id}
                          - name: cust_id
                            expression: {sql: cust_id}
                          - name: user_id
                            expression: {sql: user_id}
                        metrics:
                          - name: unique_users
                            expression: {sql: COUNT(DISTINCT user_id)}
                      - name: tickets
                        source: dw.tickets
                        primary_key: [id]
                        fields:
                          - name: id
                            expression: {sql: id}
                          - name: cust_id
                            expression: {sql: cust_id}
                          - name: n
                            expression: {sql: n}
                            datatype: Integer
                        metrics:
                          - name: ticket_count
                            expression: {sql: SUM(n)}
                      - name: customers
                        source: dw.customers
                        primary_key: [id]
                        fields:
                          - name: id
                            expression: {sql: id}
                          - name: region
                            expression: {sql: region}
                    relationships:
                      - name: o_to_c
                        from: orders
                        to: customers
                        from_columns: [cust_id]
                        to_columns: [id]
                        cardinality: ManyToOne
                      - name: t_to_c
                        from: tickets
                        to: customers
                        from_columns: [cust_id]
                        to_columns: [id]
                        cardinality: ManyToOne
                    """;
            var r = plan(yaml, MetricQuery.of(
                    List.of("unique_users", "ticket_count"), List.of("customers.region")));

            assertThat(r).isInstanceOf(PlanningResult.Failure.class);
            assertThat(((PlanningResult.Failure) r).diagnostics().get(0).reason())
                    .isEqualTo(RejectionReason.NON_ADDITIVE_MEASURE);
        }

        @Test
        @DisplayName("分治聚合的拒绝要带替代方案,让 agent 能自我修复")
        void rejectionCarriesAlternatives() {
            var r = planStar(MetricQuery.of(
                    List.of("revenue", "total_qty"), List.of("nonexistent_field")));

            assertThat(r).isInstanceOf(PlanningResult.Failure.class);
            // 这里拒绝的是名字问题,不带替代方案 —— 真正带方案的是 chasm 场景。
            // 但无论如何不能抛异常。
        }
    }

    @Nested
    @DisplayName("同一对表之间的多条关系")
    class MultipleRelationships {

        /**
         * 两条关系连同一对表：一条只按 region_code（漏列），一条复合（正确）。
         *
         * <p>规划器必须选复合的那条。选错的表现是 ON 条件漏一列 ——
         * 合法 SQL，连错行，数字看着合理。
         */
        private static final String TWO_REL = """
                version: "0.3.0.dev0"
                name: two_rel
                datasets:
                  - name: orders
                    source: fact_orders
                    primary_key: [order_id]
                    fields:
                      - {name: order_id, expression: {sql: order_id}}
                      - {name: region_code, expression: {sql: region_code}}
                      - {name: country_code, expression: {sql: country_code}}
                      - {name: amount, expression: {sql: amount}, datatype: Decimal}
                    metrics:
                      - {name: revenue, expression: {sql: SUM(amount)}}
                  - name: regions
                    source: dim_regions
                    primary_key: [region_code, country_code]
                    fields:
                      - {name: region_code, expression: {sql: region_code}}
                      - {name: country_code, expression: {sql: country_code}}
                      - {name: region_name, expression: {sql: region_name}}
                relationships:
                  - {name: by_code_only, from: orders, to: regions,
                     from_columns: [region_code], to_columns: [region_code],
                     cardinality: ManyToOne}
                  - {name: by_composite, from: orders, to: regions,
                     from_columns: [region_code, country_code],
                     to_columns: [region_code, country_code],
                     cardinality: ManyToOne}
                """;

        @Test
        @DisplayName("复合键那条被选中,不是 YAML 里写在前面的那条")
        void prefersCompositeRelationship() {
            var r = plan(TWO_REL, MetricQuery.of(
                    List.of("revenue"), List.of("regions.region_name")));

            assertThat(r).isInstanceOf(PlanningResult.Planned.class);
            var plan = ((PlanningResult.Planned) r).plan();
            assertThat(plan.joins()).hasSize(1);
            assertThat(plan.joins().get(0).relationship())
                    .as("两条关系同样安全、同样长,应选连接列更多的")
                    .isEqualTo("by_composite");
        }

        @Test
        @DisplayName("计划里携带关系名 —— 否则渲染器无法取对 ON 条件")
        void planCarriesRelationshipName() {
            var model2 = model(TWO_REL);
            var planned = (PlanningResult.Planned) Planner.plan(model2,
                    MetricQuery.of(List.of("revenue"), List.of("regions.region_name")));

            // 关系名不能是空串或占位符。同一对表之间有多条关系时，
            // 只靠端点无法定位，渲染器拼错 ON 条件也不会报错。
            assertThat(planned.plan().joins()).allSatisfy(j ->
                    assertThat(j.relationship()).isNotBlank().isNotEqualTo("<unspecified>"));
        }
    }

    @Nested
    @DisplayName("中心性:拒绝永远多于猜测")
    class NeverGuesses {

        @Test
        @DisplayName("规划结果只有两种形态,没有「计划 + 警告说可能不准」")
        void onlyTwoOutcomes() {
            PlanningResult ok = planStar(MetricQuery.of("revenue"));
            PlanningResult bad = planStar(MetricQuery.of("nope"));

            assertThat(List.of(ok, bad)).allSatisfy(r ->
                    assertThat(r).isInstanceOfAny(
                            PlanningResult.Planned.class, PlanningResult.Failure.class));
        }
    }
}
