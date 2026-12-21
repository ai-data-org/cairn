package com.liusongbo.cairn.exec;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 复杂形状的夹具：专门用来压规划器的路径选择。
 *
 * <h2>为什么需要第二个夹具</h2>
 *
 * <p>{@link Fixture} 是两条事实 + 一个维度的最简形状。它能验证 fan trap 与
 * 分治聚合，但压不到路径规划里的这几个问题：
 *
 * <ul>
 *   <li><b>雪花（两跳维度）</b>：orders → product → category。
 *       一个 join 计划要正确串起两跳，而不是只连一跳</li>
 *   <li><b>多目标不同分支</b>：按 category 与 brand 同时分组时，
 *       一个两跳、一个一跳，合并后的 join 顺序与去重</li>
 *   <li><b>菱形</b>：同一个维度有两条可达路径。规划器必须选一条，
 *       而不是两条都写进 SQL（那会 join 两次同一张表）</li>
 *   <li><b>跨事实的共享维度</b>：两个事实表都连到 customers，
 *       各自的分治聚合要能独立到达</li>
 * </ul>
 *
 * <h2>手算的期望值</h2>
 *
 * <pre>
 * 商品：p1(类别=电子, 品牌=A), p2(类别=电子, 品牌=B), p3(类别=家居, 品牌=A)
 * 客户：c1(华东), c2(华北)
 *
 * 订单：o1 c1 p1 100；o2 c1 p2 50；o3 c2 p3 30
 * 明细：o1→3, o2→1, o3→2
 *
 * 按类别：电子 150、家居 30
 * 按品牌：A 130（p1 100 + p3 30）、B 50
 * 按区域：华东 150、华北 30
 * 按类别+品牌：电子/A 100、电子/B 50、家居/A 30
 * </pre>
 */
public final class ComplexFixture {

    private ComplexFixture() {
    }

    /** 建表并灌数据（MySQL / PostgreSQL 通用）。 */
    public static void createSchema(Connection conn) throws SQLException {
        try (Statement s = conn.createStatement()) {
            s.execute("DROP TABLE IF EXISTS fact_items");
            s.execute("DROP TABLE IF EXISTS fact_orders");
            s.execute("DROP TABLE IF EXISTS fact_returns");
            s.execute("DROP TABLE IF EXISTS dim_product");
            s.execute("DROP TABLE IF EXISTS dim_category");
            s.execute("DROP TABLE IF EXISTS dim_customers");

            s.execute("""
                    CREATE TABLE dim_category (
                      category_id VARCHAR(16) PRIMARY KEY,
                      name        VARCHAR(32) NOT NULL
                    )
                    """);
            // product → category：两跳维度的中间层
            s.execute("""
                    CREATE TABLE dim_product (
                      product_id  VARCHAR(16) PRIMARY KEY,
                      category_id VARCHAR(16) NOT NULL,
                      brand       VARCHAR(16) NOT NULL
                    )
                    """);
            s.execute("""
                    CREATE TABLE dim_customers (
                      customer_id VARCHAR(16) PRIMARY KEY,
                      region      VARCHAR(16) NOT NULL
                    )
                    """);
            s.execute("""
                    CREATE TABLE fact_orders (
                      order_id    VARCHAR(16) PRIMARY KEY,
                      customer_id VARCHAR(16) NOT NULL,
                      product_id  VARCHAR(16) NOT NULL,
                      order_date  DATE NOT NULL,
                      amount      DECIMAL(10,2) NOT NULL
                    )
                    """);
            s.execute("""
                    CREATE TABLE fact_items (
                      item_id  VARCHAR(16) PRIMARY KEY,
                      order_id VARCHAR(16) NOT NULL,
                      qty      INT NOT NULL
                    )
                    """);
            // 第二个事实表也连 customers —— 验证分治聚合各自能到达共享维度
            s.execute("""
                    CREATE TABLE fact_returns (
                      return_id   VARCHAR(16) PRIMARY KEY,
                      customer_id VARCHAR(16) NOT NULL,
                      return_qty  INT NOT NULL
                    )
                    """);

            s.execute("""
                    INSERT INTO dim_category VALUES ('cat_elec', '电子'), ('cat_home', '家居')
                    """);
            s.execute("""
                    INSERT INTO dim_product VALUES
                      ('p1', 'cat_elec', 'A'),
                      ('p2', 'cat_elec', 'B'),
                      ('p3', 'cat_home', 'A')
                    """);
            s.execute("""
                    INSERT INTO dim_customers VALUES ('c1', '华东'), ('c2', '华北')
                    """);
            s.execute("""
                    INSERT INTO fact_orders VALUES
                      ('o1', 'c1', 'p1', '2024-01-15', 100.00),
                      ('o2', 'c1', 'p2', '2024-02-20',  50.00),
                      ('o3', 'c2', 'p3', '2024-02-05',  30.00)
                    """);
            s.execute("""
                    INSERT INTO fact_items VALUES ('i1', 'o1', 3), ('i2', 'o2', 1), ('i3', 'o3', 2)
                    """);
            s.execute("""
                    INSERT INTO fact_returns VALUES ('r1', 'c1', 1), ('r2', 'c2', 4)
                    """);
        }
    }

    /** Doris 版本：数据模型、分桶、异步 DDL 三处不同（理由见 Fixture）。 */
    public static void createSchemaForDoris(Connection conn) throws SQLException {
        try (Statement s = conn.createStatement()) {
            for (String t : new String[]{"fact_items", "fact_orders", "fact_returns",
                    "dim_product", "dim_category", "dim_customers"}) {
                s.execute("DROP TABLE IF EXISTS " + t);
            }

            createDoris(s, "dim_category", "category_id VARCHAR(16) NOT NULL, name VARCHAR(32) NOT NULL", "category_id");
            createDoris(s, "dim_product",
                    "product_id VARCHAR(16) NOT NULL, category_id VARCHAR(16) NOT NULL, brand VARCHAR(16) NOT NULL",
                    "product_id");
            createDoris(s, "dim_customers", "customer_id VARCHAR(16) NOT NULL, region VARCHAR(16) NOT NULL", "customer_id");
            createDoris(s, "fact_orders",
                    "order_id VARCHAR(16) NOT NULL, customer_id VARCHAR(16) NOT NULL, "
                            + "product_id VARCHAR(16) NOT NULL, order_date DATE NOT NULL, amount DECIMAL(10,2) NOT NULL",
                    "order_id");
            createDoris(s, "fact_items", "item_id VARCHAR(16) NOT NULL, order_id VARCHAR(16) NOT NULL, qty INT NOT NULL", "item_id");
            createDoris(s, "fact_returns",
                    "return_id VARCHAR(16) NOT NULL, customer_id VARCHAR(16) NOT NULL, return_qty INT NOT NULL",
                    "return_id");

            for (String t : new String[]{"dim_category", "dim_product", "dim_customers",
                    "fact_orders", "fact_items", "fact_returns"}) {
                waitForTable(conn, t);
            }

            s.execute("INSERT INTO dim_category VALUES ('cat_elec', '电子'), ('cat_home', '家居')");
            s.execute("""
                    INSERT INTO dim_product VALUES
                      ('p1', 'cat_elec', 'A'), ('p2', 'cat_elec', 'B'), ('p3', 'cat_home', 'A')
                    """);
            s.execute("INSERT INTO dim_customers VALUES ('c1', '华东'), ('c2', '华北')");
            s.execute("""
                    INSERT INTO fact_orders VALUES
                      ('o1', 'c1', 'p1', '2024-01-15', 100.00),
                      ('o2', 'c1', 'p2', '2024-02-20',  50.00),
                      ('o3', 'c2', 'p3', '2024-02-05',  30.00)
                    """);
            s.execute("INSERT INTO fact_items VALUES ('i1', 'o1', 3), ('i2', 'o2', 1), ('i3', 'o3', 2)");
            s.execute("INSERT INTO fact_returns VALUES ('r1', 'c1', 1), ('r2', 'c2', 4)");
        }
    }

    private static void createDoris(Statement s, String table, String columns, String key)
            throws SQLException {
        s.execute("CREATE TABLE " + table + " (" + columns + ") UNIQUE KEY(" + key + ") "
                + "DISTRIBUTED BY HASH(" + key + ") BUCKETS 1 "
                + "PROPERTIES (\"replication_num\" = \"1\")");
    }

    private static void waitForTable(Connection conn, String table) throws SQLException {
        for (int i = 0; i < 60; i++) {
            try (Statement s = conn.createStatement();
                 var rs = s.executeQuery("SELECT COUNT(*) FROM information_schema.tables "
                         + "WHERE table_name = '" + table + "'")) {
                if (rs.next() && rs.getInt(1) > 0) {
                    return;
                }
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SQLException("等待建表被中断:" + table, e);
            }
        }
        throw new SQLException("建表超时（30s）:" + table);
    }

    /**
     * 对应的 Ossie 模型。
     *
     * <p>关系图：
     * <pre>
     * fact_items --多对一--> fact_orders --多对一--> dim_customers
     *                                    --多对一--> dim_product --多对一--> dim_category
     * fact_returns --多对一--> dim_customers
     * </pre>
     *
     * <p>{@code orders → product → category} 是<b>两跳</b>路径。
     * {@code items} 到 {@code category} 要三跳。
     */
    public static final String MODEL = """
            version: "0.3.0.dev0"
            name: complex_fixture
            datasets:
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
              - name: returns
                source: fact_returns
                primary_key: [return_id]
                fields:
                  - name: return_id
                    expression: {sql: return_id}
                  - name: customer_id
                    expression: {sql: customer_id}
                  - name: return_qty
                    expression: {sql: return_qty}
                    datatype: Integer
                metrics:
                  - name: returned_qty
                    expression: {sql: SUM(return_qty)}
                    datatype: Integer
              - name: orders
                source: fact_orders
                primary_key: [order_id]
                fields:
                  - name: order_id
                    expression: {sql: order_id}
                  - name: customer_id
                    expression: {sql: customer_id}
                  - name: product_id
                    expression: {sql: product_id}
                  - name: order_date
                    expression: {sql: order_date}
                    datatype: Date
                    dimension: {is_time: true}
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
                metrics:
                  - name: revenue
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
              - name: products
                source: dim_product
                primary_key: [product_id]
                fields:
                  - name: product_id
                    expression: {sql: product_id}
                  - name: category_id
                    expression: {sql: category_id}
                  - name: brand
                    expression: {sql: brand}
                    datatype: String
              - name: categories
                source: dim_category
                primary_key: [category_id]
                fields:
                  - name: category_id
                    expression: {sql: category_id}
                  - name: name
                    expression: {sql: name}
                    datatype: String
              - name: customers
                source: dim_customers
                primary_key: [customer_id]
                fields:
                  - name: customer_id
                    expression: {sql: customer_id}
                  - name: region
                    expression: {sql: region}
                    datatype: String
            relationships:
              - name: items_to_order
                from: order_items
                to: orders
                from_columns: [order_id]
                to_columns: [order_id]
                cardinality: ManyToOne
              - name: returns_to_customer
                from: returns
                to: customers
                from_columns: [customer_id]
                to_columns: [customer_id]
                cardinality: ManyToOne
              - name: order_to_customer
                from: orders
                to: customers
                from_columns: [customer_id]
                to_columns: [customer_id]
                cardinality: ManyToOne
              - name: order_to_product
                from: orders
                to: products
                from_columns: [product_id]
                to_columns: [product_id]
                cardinality: ManyToOne
              - name: product_to_category
                from: products
                to: categories
                from_columns: [category_id]
                to_columns: [category_id]
                cardinality: ManyToOne
            """;

    // ── 手写的正确 SQL ──

    public static final String EXPECTED_REVENUE_BY_CATEGORY = """
            SELECT cat.name AS name, SUM(o.amount) AS revenue
            FROM fact_orders o
            JOIN dim_product p ON o.product_id = p.product_id
            JOIN dim_category cat ON p.category_id = cat.category_id
            GROUP BY cat.name
            """;

    public static final String EXPECTED_REVENUE_BY_BRAND = """
            SELECT p.brand AS brand, SUM(o.amount) AS revenue
            FROM fact_orders o
            JOIN dim_product p ON o.product_id = p.product_id
            GROUP BY p.brand
            """;

    public static final String EXPECTED_REVENUE_BY_CATEGORY_AND_BRAND = """
            SELECT cat.name AS name, p.brand AS brand, SUM(o.amount) AS revenue
            FROM fact_orders o
            JOIN dim_product p ON o.product_id = p.product_id
            JOIN dim_category cat ON p.category_id = cat.category_id
            GROUP BY cat.name, p.brand
            """;

    public static final String EXPECTED_REVENUE_AND_RETURNS_BY_REGION = """
            WITH rev AS (
              SELECT c.region AS region, SUM(o.amount) AS revenue
              FROM fact_orders o
              JOIN dim_customers c ON o.customer_id = c.customer_id
              GROUP BY c.region
            ),
            ret AS (
              SELECT c.region AS region, SUM(r.return_qty) AS returned_qty
              FROM fact_returns r
              JOIN dim_customers c ON r.customer_id = c.customer_id
              GROUP BY c.region
            )
            SELECT rev.region AS region, rev.revenue AS revenue, ret.returned_qty AS returned_qty
            FROM rev
            JOIN ret ON rev.region = ret.region
            """;
}
