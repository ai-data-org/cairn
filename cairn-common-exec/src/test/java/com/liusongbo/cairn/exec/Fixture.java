package com.liusongbo.cairn.exec;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 差分测试的夹具：一个数据量很小、但**刻意包含坑**的星型模型。
 *
 * <h2>数据怎么设计的</h2>
 *
 * <p>不是随机数据。每一处都对应一个具体的错误模式：
 *
 * <ul>
 *   <li><b>一个客户两笔订单</b> —— fan trap 的温床。按客户汇总时如果
 *       拿订单数去乘金额，数字会翻倍</li>
 *   <li><b>一笔订单三个明细</b> —— order_items 与 orders 一对多。
 *       "按区域汇总订单金额"必须先在订单粒度聚合，否则金额按明细行数重复</li>
 *   <li><b>两个客户在同一个区域，一个客户没订单</b> —— 前者验证分组求和，
 *       后者验证 LEFT JOIN 时维度不丢（没有订单的客户应出现在结果里，值为 0 或 NULL）</li>
 *   <li><b>金额是 DECIMAL 且带小数</b> —— 验证不是浮点误差掩盖了差异</li>
 * </ul>
 *
 * <h2>手算的期望值</h2>
 *
 * <pre>
 * 客户       区域     订单金额           明细数量
 * c1        华东     100 + 50 = 150      (100→1+2=3, 50→1)   合计 4
 * c2        华东     30                  (30→2)               合计 2
 * c3        华北     0（无订单）          0
 *
 * 按区域：
 *   华东：收入 180，明细数量 6
 *   华北：收入 0 / NULL，明细数量 0 / NULL
 * </pre>
 *
 * <p>这些数字写在测试的断言里，而且是手算的 —— 不是从 Cairn 的输出反推的。
 */
public final class Fixture {

    private Fixture() {
    }

    /**
     * 建表并灌数据 —— MySQL / PostgreSQL 通用写法。
     *
     * <p>用的小写标识符与列名。MySQL 与 PG 都接受 —— 注意 PG 会把未加引号的
     * 标识符转成小写，而 MySQL 在 Linux 上大小写敏感。两者都小写是最省心的对齐点。
     *
     * <p><b>Doris 不能直接用这一份</b>：它要求表声明数据模型（UNIQUE KEY / DUPLICATE KEY）
     * 与分桶（DISTRIBUTED BY），而且 DDL 与 DML 是异步的。见 {@link #createSchemaForDoris}。
     */
    public static void createSchema(Connection conn) throws SQLException {
        try (Statement s = conn.createStatement()) {
            s.execute("DROP TABLE IF EXISTS fact_order_items");
            s.execute("DROP TABLE IF EXISTS fact_orders");
            s.execute("DROP TABLE IF EXISTS dim_customers");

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
                      order_date  DATE NOT NULL,
                      amount      DECIMAL(10,2) NOT NULL
                    )
                    """);
            s.execute("""
                    CREATE TABLE fact_order_items (
                      item_id  VARCHAR(16) PRIMARY KEY,
                      order_id VARCHAR(16) NOT NULL,
                      qty      INT NOT NULL
                    )
                    """);

            s.execute("""
                    INSERT INTO dim_customers (customer_id, region) VALUES
                      ('c1', '华东'),
                      ('c2', '华东'),
                      ('c3', '华北')
                    """);
            s.execute("""
                    INSERT INTO fact_orders (order_id, customer_id, order_date, amount) VALUES
                      ('o1', 'c1', '2024-01-15', 100.00),
                      ('o2', 'c1', '2024-02-20',  50.00),
                      ('o3', 'c2', '2024-02-05',  30.00)
                    """);
            s.execute("""
                    INSERT INTO fact_order_items (item_id, order_id, qty) VALUES
                      ('i1', 'o1', 1),
                      ('i2', 'o1', 2),
                      ('i3', 'o2', 1),
                      ('i4', 'o3', 2)
                    """);
        }
    }

    /**
     * Doris 专用的建表与灌数。
     *
     * <h2>三处必须不同</h2>
     *
     * <ol>
     *   <li><b>每张表必须声明数据模型。</b>Doris 没有「普通表」——
     *       要么 UNIQUE KEY（按 key 去重），要么 DUPLICATE KEY（不去重）。
     *       维度表用 UNIQUE KEY，事实表也用 UNIQUE KEY（主键唯一），
     *       语义与 MySQL 的 PRIMARY KEY 一致</li>
     *   <li><b>必须 DISTRIBUTED BY HASH。</b>不写会报语法错</li>
     *   <li><b>DDL 是异步的。</b>建完表立刻 INSERT 可能报「表不存在」。
     *       所以每张表建完要轮询 information_schema 等到可见</li>
     * </ol>
     *
     * <p>这些差异不影响差分测试的意义 —— 测试的是 <b>SQL 生成</b>，不是建表。
     * 只要两边装的是同一份数据，比较就是公平的。
     */
    public static void createSchemaForDoris(Connection conn) throws SQLException {
        try (Statement s = conn.createStatement()) {
            s.execute("DROP TABLE IF EXISTS fact_order_items");
            s.execute("DROP TABLE IF EXISTS fact_orders");
            s.execute("DROP TABLE IF EXISTS dim_customers");

            s.execute("""
                    CREATE TABLE dim_customers (
                      customer_id VARCHAR(16) NOT NULL,
                      region      VARCHAR(16) NOT NULL
                    ) UNIQUE KEY(customer_id)
                    DISTRIBUTED BY HASH(customer_id) BUCKETS 1
                    PROPERTIES ("replication_num" = "1")
                    """);
            s.execute("""
                    CREATE TABLE fact_orders (
                      order_id    VARCHAR(16) NOT NULL,
                      customer_id VARCHAR(16) NOT NULL,
                      order_date  DATE NOT NULL,
                      amount      DECIMAL(10,2) NOT NULL
                    ) UNIQUE KEY(order_id)
                    DISTRIBUTED BY HASH(order_id) BUCKETS 1
                    PROPERTIES ("replication_num" = "1")
                    """);
            s.execute("""
                    CREATE TABLE fact_order_items (
                      item_id  VARCHAR(16) NOT NULL,
                      order_id VARCHAR(16) NOT NULL,
                      qty      INT NOT NULL
                    ) UNIQUE KEY(item_id)
                    DISTRIBUTED BY HASH(item_id) BUCKETS 1
                    PROPERTIES ("replication_num" = "1")
                    """);

            // 等三张表都可见。Doris 的 DDL 是异步的。
            waitForTable(conn, "dim_customers");
            waitForTable(conn, "fact_orders");
            waitForTable(conn, "fact_order_items");

            s.execute("""
                    INSERT INTO dim_customers VALUES
                      ('c1', '华东'),
                      ('c2', '华东'),
                      ('c3', '华北')
                    """);
            s.execute("""
                    INSERT INTO fact_orders VALUES
                      ('o1', 'c1', '2024-01-15', 100.00),
                      ('o2', 'c1', '2024-02-20',  50.00),
                      ('o3', 'c2', '2024-02-05',  30.00)
                    """);
            s.execute("""
                    INSERT INTO fact_order_items VALUES
                      ('i1', 'o1', 1),
                      ('i2', 'o1', 2),
                      ('i3', 'o2', 1),
                      ('i4', 'o3', 2)
                    """);
        }
    }

    /** 轮询直到表在 information_schema 里可见。 */
    private static void waitForTable(Connection conn, String table) throws SQLException {
        for (int i = 0; i < 60; i++) {
            try (Statement s = conn.createStatement();
                 var rs = s.executeQuery(
                         "SELECT COUNT(*) FROM information_schema.tables WHERE table_name = '"
                                 + table + "'")) {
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
     * 与 {@link #createSchema} 对应的 Ossie 模型。
     *
     * <p>注意:{@code fact_order_items} 与 {@code fact_orders} 之间的 relationship
     * 标的是 {@code ManyToOne}(明细 → 订单)。这正是 fan trap 的判定依据。
     */
    public static final String MODEL = """
            version: "0.3.0.dev0"
            name: exec_fixture
            datasets:
              - name: order_items
                source: fact_order_items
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
                  - name: total_qty
                    expression: {sql: SUM(qty)}
                    datatype: Integer
              - name: orders
                source: fact_orders
                primary_key: [order_id]
                fields:
                  - name: order_id
                    expression: {sql: order_id}
                  - name: customer_id
                    expression: {sql: customer_id}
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
              - name: order_to_customer
                from: orders
                to: customers
                from_columns: [customer_id]
                to_columns: [customer_id]
                cardinality: ManyToOne
            """;

    // ────────────────────────────────────────────────────────────
    // 手写的正确 SQL。差分测试的对照基准。
    //
    // 这些 SQL 必须**两库通用** —— 否则「同一份对照」在两种方言上
    // 验证的就不是同一件事。所以避免任何方言特有的函数。
    // ────────────────────────────────────────────────────────────

    /** 按区域汇总订单金额。先在订单粒度聚合,再 join 维度 —— 这是"正确"的写法。 */
    public static final String EXPECTED_REVENUE_BY_REGION = """
            SELECT c.region AS region, SUM(o.amount) AS revenue
            FROM fact_orders o
            JOIN dim_customers c ON o.customer_id = c.customer_id
            GROUP BY c.region
            """;

    /** 按区域汇总明细数量。 */
    public static final String EXPECTED_QTY_BY_REGION = """
            SELECT c.region AS region, SUM(i.qty) AS total_qty
            FROM fact_order_items i
            JOIN fact_orders o ON i.order_id = o.order_id
            JOIN dim_customers c ON o.customer_id = c.customer_id
            GROUP BY c.region
            """;

    /**
     * 分治聚合的对照:两个事实各自在自己的粒度上聚合,再按维度合并。
     *
     * <p><b>这是最容易写错的一个。</b>如果直接 join 两个事实表再聚合,
     * 金额会按明细行数重复(见 design.md §0.4)。
     */
    public static final String EXPECTED_REVENUE_AND_QTY_BY_REGION = """
            WITH rev AS (
              SELECT c.region AS region, SUM(o.amount) AS revenue
              FROM fact_orders o
              JOIN dim_customers c ON o.customer_id = c.customer_id
              GROUP BY c.region
            ),
            qty AS (
              SELECT c.region AS region, SUM(i.qty) AS total_qty
              FROM fact_order_items i
              JOIN fact_orders o ON i.order_id = o.order_id
              JOIN dim_customers c ON o.customer_id = c.customer_id
              GROUP BY c.region
            )
            SELECT rev.region AS region, rev.revenue AS revenue, qty.total_qty AS total_qty
            FROM rev
            JOIN qty ON rev.region = qty.region
            """;

    /**
     * 按月汇总营收 —— <b>方言相关</b>，所以由调用方按方言提供覆盖。
     *
     * <p>这里给的是标准写法；PG 直接用 {@code DATE_TRUNC} 也可以，
     * 但为了「同一份对照」的原则，改成两库通用的 {@code EXTRACT} 拼接。
     */
    public static final String EXPECTED_MONTHLY_REVENUE = """
            SELECT EXTRACT(YEAR FROM order_date) AS y,
                   EXTRACT(MONTH FROM order_date) AS m,
                   SUM(amount) AS revenue
            FROM fact_orders
            GROUP BY EXTRACT(YEAR FROM order_date), EXTRACT(MONTH FROM order_date)
            """;
}
