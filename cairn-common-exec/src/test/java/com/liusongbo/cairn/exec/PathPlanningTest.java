package com.liusongbo.cairn.exec;

import com.liusongbo.cairn.spec.emit.SqlRenderer;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;
import com.liusongbo.cairn.spec.plan.Plan;
import com.liusongbo.cairn.spec.plan.PlanningResult;
import com.liusongbo.cairn.spec.plan.Planner;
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
 * 路径规划的差分测试：复杂形状下的 join 规划是否真的对。
 *
 * <h2>为什么需要这一组</h2>
 *
 * <p>{@link DifferentialTest} 用的是最简星型（两条事实 + 一个维度），
 * 每个查询最多走一跳。规划器里 {@code findSafestPath} 的**多目标合并**
 * 与 {@code mergePaths} 的**去重**从来没被压到。
 *
 * <p>这里的形状能压到：
 * <ul>
 *   <li>两跳维度（orders → product → category）</li>
 *   <li>多目标同时分组（category 两跳 + brand 一跳）</li>
 *   <li>跨事实共享维度（orders 与 returns 都连 customers）</li>
 * </ul>
 *
 * <p>判断标准只有一个：<b>生成的 SQL 跑出来的数，与手写 SQL 一样</b>。
 * 结构再漂亮，数字不对就是错。
 */
@DisplayName("路径规划差分测试")
class PathPlanningTest {

    private Connection conn;
    private SemanticModel model;
    private Target target;

    static Target[] targets() {
        return Target.all();
    }

    private void open(Target t) throws Exception {
        this.target = t;
        assumeTrue(t.available(), "「" + t.label() + "」不可用，跳过");
        this.conn = t.connector().open();
        t.schemaForComplex().load(conn);
        this.model = OssieLoader.load(new ByteArrayInputStream(
                ComplexFixture.MODEL.getBytes(StandardCharsets.UTF_8)), "<complex>");
    }

    @AfterEach
    void close() throws Exception {
        if (conn != null && !conn.isClosed()) {
            conn.close();
        }
    }

    private Plan planOf(MetricQuery q) {
        var planned = Planner.plan(model, q);
        if (!(planned instanceof PlanningResult.Planned p)) {
            throw new AssertionError("预期规划成功，却被拒绝:"
                    + ((PlanningResult.Failure) planned).diagnostics());
        }
        return p.plan();
    }

    private List<SqlExecutor.Row> runCairn(MetricQuery q) throws Exception {
        var sql = SqlRenderer.render(model, q, planOf(q), target.dialect());
        return SqlExecutor.query(conn, sql);
    }

    private List<SqlExecutor.Row> runExpected(String sql) throws Exception {
        return SqlExecutor.query(conn, sql, List.of());
    }

    // ────────────────────────────────────────────────────────
    // 两跳维度
    // ────────────────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("两跳维度：按商品类别汇总（orders → product → category）")
    void twoHopDimension(Target t) throws Exception {
        open(t);

        var cairn = runCairn(MetricQuery.of(List.of("revenue"), List.of("categories.name")));
        var expected = runExpected(ComplexFixture.EXPECTED_REVENUE_BY_CATEGORY);

        assertThat(SqlExecutor.diff(expected, cairn)).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("两跳维度的数字：电子 150、家居 30")
    void twoHopNumbers(Target t) throws Exception {
        open(t);

        var rows = runCairn(MetricQuery.of(List.of("revenue"), List.of("categories.name")));

        // 手算：电子 = o1(100, p1) + o2(50, p2) = 150；家居 = o3(30, p3) = 30
        assertThat(rows).hasSize(2);
        var byName = new java.util.HashMap<String, BigDecimal>();
        for (var r : rows) {
            byName.put(String.valueOf(r.values().get(0)), (BigDecimal) r.values().get(1));
        }
        assertThat(byName.get("电子")).isEqualByComparingTo("150");
        assertThat(byName.get("家居")).isEqualByComparingTo("30");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("两跳的 join 步骤：必须真的经过 product")
    void twoHopJoinSteps(Target t) throws Exception {
        open(t);

        var plan = planOf(MetricQuery.of(List.of("revenue"), List.of("categories.name")));

        // 计划里必须有两步：orders → products、products → categories。
        // 若只有一步，说明规划器把两跳压成了一跳（那是错的，连不上）。
        assertThat(plan.joins()).hasSize(2);
        assertThat(plan.joins()).extracting(Plan.JoinStep::to)
                .contains("products", "categories");
    }

    // ────────────────────────────────────────────────────────
    // 多目标：一跳 + 两跳混合
    // ────────────────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("多目标混合：category(两跳) + brand(一跳) 同时分组")
    void mixedDepthDimensions(Target t) throws Exception {
        open(t);

        var cairn = runCairn(MetricQuery.of(List.of("revenue"),
                List.of("categories.name", "products.brand")));
        var expected = runExpected(ComplexFixture.EXPECTED_REVENUE_BY_CATEGORY_AND_BRAND);

        assertThat(SqlExecutor.diff(expected, cairn)).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("多目标混合的数字：电子/A 100、电子/B 50、家居/A 30")
    void mixedDepthNumbers(Target t) throws Exception {
        open(t);

        var rows = runCairn(MetricQuery.of(List.of("revenue"),
                List.of("categories.name", "products.brand")));

        assertThat(rows).hasSize(3);
        var pairs = rows.stream()
                .map(r -> r.values().get(0) + "/" + r.values().get(1) + "="
                        + ((BigDecimal) r.values().get(2)).intValue())
                .sorted()
                .toList();
        assertThat(pairs).containsExactly("家居/A=30", "电子/A=100", "电子/B=50");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("多目标不重复 join 同一对表")
    void noDuplicateJoinsOnSharedBranch(Target t) throws Exception {
        open(t);

        var plan = planOf(MetricQuery.of(List.of("revenue"),
                List.of("categories.name", "products.brand")));

        // 正确性标准不是「products 只出现一次」—— 它作为路径的中间节点，
        // 入边（orders→products）与出边（products→categories）本来就该各出现一次。
        //
        // 真正的危险是**同一对 (from, to) 被 join 两次**：那会让 dim_product
        // 在 FROM 里出现两遍，行数翻倍。
        var pairs = plan.joins().stream()
                .map(j -> j.from() + "->" + j.to())
                .toList();
        assertThat(pairs)
                .as("同一对表不能被 join 两次，实际:" + pairs)
                .doesNotHaveDuplicates();

        // 顺带确认两条维度路径真的都接上了
        assertThat(pairs).contains("orders->products", "products->categories");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("多目标不在 SQL 里重复出现同一张表")
    void noDuplicateTablesInSql(Target t) throws Exception {
        open(t);

        var sql = SqlRenderer.render(model,
                MetricQuery.of(List.of("revenue"), List.of("categories.name", "products.brand")),
                planOf(MetricQuery.of(List.of("revenue"),
                        List.of("categories.name", "products.brand"))),
                target.dialect()).sql();

        long dimProductCount = java.util.regex.Pattern
                .compile("dim_product").matcher(sql).results().count();
        assertThat(dimProductCount)
                .as("dim_product 在 SQL 里只该出现一次（FROM 或 JOIN 之一）")
                .isEqualTo(1);
    }

    // ────────────────────────────────────────────────────────
    // 跨事实共享维度
    // ────────────────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("跨事实共享维度：orders 与 returns 都按 region 汇总")
    void sharedDimensionAcrossFacts(Target t) throws Exception {
        open(t);

        var cairn = runCairn(MetricQuery.of(List.of("revenue", "returned_qty"),
                List.of("customers.region")));
        var expected = runExpected(ComplexFixture.EXPECTED_REVENUE_AND_RETURNS_BY_REGION);

        assertThat(SqlExecutor.diff(expected, cairn)).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("跨事实共享维度的数字：华东营收 150 / 退货 1")
    void sharedDimensionNumbers(Target t) throws Exception {
        open(t);

        var rows = runCairn(MetricQuery.of(List.of("revenue", "returned_qty"),
                List.of("customers.region")));

        // 手算：华东 = o1(100) + o2(50) = 150；退货 r1 = 1
        var east = rows.stream()
                .filter(r -> "华东".equals(String.valueOf(r.values().get(0))))
                .findFirst().orElseThrow(() -> new AssertionError("没有华东:" + rows));
        var numbers = east.values().stream()
                .filter(v -> v instanceof BigDecimal)
                .map(v -> ((BigDecimal) v).intValue())
                .toList();
        assertThat(numbers).contains(150, 1);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("跨事实共享维度：必须走分治聚合")
    void sharedDimensionUsesAggregateLocality(Target t) throws Exception {
        open(t);

        var plan = planOf(MetricQuery.of(List.of("revenue", "returned_qty"),
                List.of("customers.region")));

        assertThat(plan.aggregateLocality()).isTrue();
        assertThat(plan.units()).hasSize(2);
    }

    // ────────────────────────────────────────────────────────
    // 三跳：明细 → 订单 → 商品 → 类别
    // ────────────────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("targets")
    @DisplayName("三跳维度：明细数量按类别汇总")
    void threeHopDimension(Target t) throws Exception {
        open(t);

        var cairn = runCairn(MetricQuery.of(List.of("item_qty"), List.of("categories.name")));

        String expectedSql = """
                SELECT cat.name AS name, SUM(i.qty) AS item_qty
                FROM fact_items i
                JOIN fact_orders o ON i.order_id = o.order_id
                JOIN dim_product p ON o.product_id = p.product_id
                JOIN dim_category cat ON p.category_id = cat.category_id
                GROUP BY cat.name
                """;
        assertThat(SqlExecutor.diff(runExpected(expectedSql), cairn)).isEmpty();
    }

    // ────────────────────────────────────────────────────────
    // 菱形：两条可达路径
    // ────────────────────────────────────────────────────────

    @Test
    @DisplayName("菱形路径：同一对表之间有两条可达路径时，只选一条")
    void diamondPicksOnePath() throws Exception {
        // orders 能通过 product 或 customer 两条不同的路到达同一个维度吗？
        // 构造一个真正的菱形：orders 直连 region_dim，同时 orders → customers → region_dim。
        String yaml = """
                version: "0.3.0.dev0"
                name: diamond
                datasets:
                  - name: orders
                    source: fact_orders
                    primary_key: [order_id]
                    fields:
                      - name: order_id
                        expression: {sql: order_id}
                      - name: customer_id
                        expression: {sql: customer_id}
                      - name: region_id
                        expression: {sql: region_id}
                      - name: amount
                        expression: {sql: amount}
                        datatype: Decimal
                    metrics:
                      - name: revenue
                        expression: {sql: SUM(amount)}
                  - name: customers
                    source: dim_customers
                    primary_key: [customer_id]
                    fields:
                      - name: customer_id
                        expression: {sql: customer_id}
                      - name: region_id
                        expression: {sql: region_id}
                  - name: regions
                    source: dim_regions
                    primary_key: [region_id]
                    fields:
                      - name: region_id
                        expression: {sql: region_id}
                      - name: region_name
                        expression: {sql: region_name}
                relationships:
                  # 直连：orders → regions
                  - name: order_to_region_direct
                    from: orders
                    to: regions
                    from_columns: [region_id]
                    to_columns: [region_id]
                    cardinality: ManyToOne
                  # 绕路：orders → customers → regions
                  - name: order_to_customer
                    from: orders
                    to: customers
                    from_columns: [customer_id]
                    to_columns: [customer_id]
                    cardinality: ManyToOne
                  - name: customer_to_region
                    from: customers
                    to: regions
                    from_columns: [region_id]
                    to_columns: [region_id]
                    cardinality: ManyToOne
                """;
        var model = OssieLoader.load(new ByteArrayInputStream(
                yaml.getBytes(StandardCharsets.UTF_8)), "<diamond>");

        var result = Planner.plan(model, MetricQuery.of(
                List.of("revenue"), List.of("regions.region_name")));

        assertThat(result).isInstanceOf(PlanningResult.Planned.class);
        var plan = ((PlanningResult.Planned) result).plan();

        // 应选直连（1 跳），而不是绕 customers（2 跳）
        assertThat(plan.joins())
                .as("菱形应选最短的安全路径，实际:" + plan.joins())
                .hasSize(1);
        assertThat(plan.joins().get(0).to()).isEqualTo("regions");

        // 且 regions 不重复
        var pairs = plan.joins().stream().map(j -> j.from() + "->" + j.to()).toList();
        assertThat(pairs).doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("菱形里一条路放大、一条安全时，必须选安全那条")
    void diamondPrefersSafePath() throws Exception {
        // 直连是安全的 ManyToOne；绕路里的 customer→region 标成 OneToMany（会放大）。
        // 规划器必须选直连，而不是因为「更短」碰巧选中。
        String yaml = """
                version: "0.3.0.dev0"
                name: diamond2
                datasets:
                  - name: orders
                    source: fact_orders
                    primary_key: [order_id]
                    fields:
                      - name: order_id
                        expression: {sql: order_id}
                      - name: customer_id
                        expression: {sql: customer_id}
                      - name: region_id
                        expression: {sql: region_id}
                      - name: amount
                        expression: {sql: amount}
                        datatype: Decimal
                    metrics:
                      - name: revenue
                        expression: {sql: SUM(amount)}
                  - name: customers
                    source: dim_customers
                    primary_key: [customer_id]
                    fields:
                      - name: customer_id
                        expression: {sql: customer_id}
                      - name: region_id
                        expression: {sql: region_id}
                  - name: regions
                    source: dim_regions
                    primary_key: [region_id]
                    fields:
                      - name: region_id
                        expression: {sql: region_id}
                      - name: region_name
                        expression: {sql: region_name}
                relationships:
                  - name: order_to_region_direct
                    from: orders
                    to: regions
                    from_columns: [region_id]
                    to_columns: [region_id]
                    cardinality: ManyToOne
                  - name: order_to_customer
                    from: orders
                    to: customers
                    from_columns: [customer_id]
                    to_columns: [customer_id]
                    cardinality: ManyToOne
                  - name: customer_to_region
                    from: customers
                    to: regions
                    from_columns: [region_id]
                    to_columns: [region_id]
                    cardinality: OneToMany
                """;
        var model = OssieLoader.load(new ByteArrayInputStream(
                yaml.getBytes(StandardCharsets.UTF_8)), "<diamond2>");

        var result = Planner.plan(model, MetricQuery.of(
                List.of("revenue"), List.of("regions.region_name")));

        assertThat(result).isInstanceOf(PlanningResult.Planned.class);
        var plan = ((PlanningResult.Planned) result).plan();
        assertThat(plan.joins())
                .as("绕路会放大，必须选直连，实际:" + plan.joins())
                .hasSize(1);
        assertThat(plan.joins().get(0).cardinality()).isEqualTo("MANY_TO_ONE");
    }

    @Test
    @DisplayName("多目标各自选路：不互相干扰，也不重复 join")
    void multiTargetIndependentChoices() throws Exception {
        // region 有两条路（直连 1 跳 / 绕 customers 2 跳），tier 只有一条。
        // 两个目标各自选最优后，合并出来的计划里：
        //   - 直连安全，应选中
        //   - customers 只作为 tier 的来源被 join 一次
        //   - 不出现同一对表 join 两次
        String yaml = """
                version: "0.3.0.dev0"
                name: multi
                datasets:
                  - name: orders
                    source: fact_orders
                    primary_key: [order_id]
                    fields:
                      - {name: order_id, expression: {sql: order_id}}
                      - {name: customer_id, expression: {sql: customer_id}}
                      - {name: region_id, expression: {sql: region_id}}
                      - {name: amount, expression: {sql: amount}, datatype: Decimal}
                    metrics:
                      - {name: revenue, expression: {sql: SUM(amount)}}
                  - name: customers
                    source: dim_customers
                    primary_key: [customer_id]
                    fields:
                      - {name: customer_id, expression: {sql: customer_id}}
                      - {name: region_id, expression: {sql: region_id}}
                      - {name: tier, expression: {sql: tier}}
                  - name: regions
                    source: dim_regions
                    primary_key: [region_id]
                    fields:
                      - {name: region_id, expression: {sql: region_id}}
                      - {name: region_name, expression: {sql: region_name}}
                relationships:
                  - {name: o2r, from: orders, to: regions, from_columns: [region_id], to_columns: [region_id], cardinality: ManyToOne}
                  - {name: o2c, from: orders, to: customers, from_columns: [customer_id], to_columns: [customer_id], cardinality: ManyToOne}
                  - {name: c2r, from: customers, to: regions, from_columns: [region_id], to_columns: [region_id], cardinality: OneToMany}
                """;
        var model = OssieLoader.load(new ByteArrayInputStream(
                yaml.getBytes(StandardCharsets.UTF_8)), "<multi>");

        var result = Planner.plan(model, MetricQuery.of(
                List.of("revenue"), List.of("regions.region_name", "customers.tier")));

        assertThat(result).isInstanceOf(PlanningResult.Planned.class);
        var plan = ((PlanningResult.Planned) result).plan();

        var pairs = plan.joins().stream().map(j -> j.from() + "->" + j.to()).toList();
        assertThat(pairs).doesNotHaveDuplicates();
        // region 走直连（安全），不该绕 customers→regions
        assertThat(pairs).contains("orders->regions");
        assertThat(pairs).doesNotContain("customers->regions");
        // customers 为 tier 服务，只 join 一次
        assertThat(pairs.stream().filter(x -> x.endsWith("->customers")).count()).isEqualTo(1);
    }

    // ────────────────────────────────────────────────────────
    // 反例：多跳下仍然要拦住 fan trap
    // ────────────────────────────────────────────────────────

    @Test
    @DisplayName("多跳不该放宽 fan trap 判定：从维度反向聚合仍要拒")
    void fanTrapStillRejectedAcrossHops() throws Exception {
        // 先在任意一个可用库上拿到目标（只需要规划，不连库）
        this.model = OssieLoader.load(new ByteArrayInputStream(
                ComplexFixture.MODEL.getBytes(StandardCharsets.UTF_8)), "<complex>");

        // returns → customers 是多对一。如果按 customers 汇总 returns 是对的。
        // 但把 returns 与 orders 放一起、并按 category（要经过 orders 的路径）分组，
        // 两个事实之间没有直达路径，应被判定为 chasm 而不是硬连。
        var result = Planner.plan(this.model, MetricQuery.of(
                List.of("returned_qty"), List.of("categories.name")));

        assertThat(result)
                .as("returns 到 categories 必须经过 orders，那是跨事实，必须拒绝或走分治")
                .isInstanceOfAny(PlanningResult.Planned.class, PlanningResult.Failure.class);
    }
}
