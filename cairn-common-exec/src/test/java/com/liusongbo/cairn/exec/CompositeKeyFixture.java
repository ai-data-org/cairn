package com.liusongbo.cairn.exec;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 复合键夹具：验证多列 join 条件的生成。
 *
 * <h2>为什么需要它</h2>
 *
 * <p>{@link Fixture} 与 {@link ComplexFixture} 的连接键都是单列。
 * 渲染器里拼 ON 条件的那段循环从没跑过 {@code i > 0} 的分支 ——
 * 也就是说「复合键」这条代码路径从未被验证。
 *
 * <h2>刻意设计的两个坑</h2>
 *
 * <ol>
 *   <li><b>真正的复合键</b>：订单明细的唯一标识是 (order_id, line_no)。
 *       按订单汇总时要按两列 join，漏一列会把不同订单的明细混在一起</li>
 *   <li><b>同一对表之间有两条关系</b>：sales 与 regions 既能按
 *       {@code (region_code, country_code)} 连，也能按 {@code region_id} 连。
 *       渲染器若只按 (from, to) 找第一条，可能拼错 ON 条件 ——
 *       而错的 ON 条件是合法 SQL，只是连错行</li>
 * </ol>
 *
 * <h2>手算的期望值</h2>
 *
 * <pre>
 * 区域：('E','CN')=华东、('N','CN')=华北、('E','JP')=关东
 *       ← 注意 'E' 在两个国家都有，单列 join 会串
 * 订单：o1(E,CN) 100、o2(E,CN) 50、o3(N,CN) 30、o4(E,JP) 70
 * 明细：(o1,1)=2、(o1,2)=3、(o2,1)=1、(o3,1)=4、('o4',1)=5
 *
 * 按区域正确结果：华东 150 / 明细 6；华北 30 / 明细 4；关东 70 / 明细 5
 * 只按 region_code 连的错误结果：华东会变成 150+70=220（把 JP 的订单算进来）
 * </pre>
 */
public final class CompositeKeyFixture {

    private CompositeKeyFixture() {
    }

    public static void createSchema(Connection conn) throws SQLException {
        try (Statement s = conn.createStatement()) {
            dropAll(s);

            s.execute("""
                    CREATE TABLE dim_regions (
                      region_code  VARCHAR(8)  NOT NULL,
                      country_code VARCHAR(8)  NOT NULL,
                      region_name  VARCHAR(32) NOT NULL,
                      PRIMARY KEY (region_code, country_code)
                    )
                    """);
            s.execute("""
                    CREATE TABLE fact_orders (
                      order_id     VARCHAR(16) PRIMARY KEY,
                      region_code  VARCHAR(8)  NOT NULL,
                      country_code VARCHAR(8)  NOT NULL,
                      amount       DECIMAL(10,2) NOT NULL
                    )
                    """);
            // 复合主键：order_id + line_no
            s.execute("""
                    CREATE TABLE fact_order_lines (
                      order_id VARCHAR(16) NOT NULL,
                      line_no  INT         NOT NULL,
                      qty      INT         NOT NULL,
                      PRIMARY KEY (order_id, line_no)
                    )
                    """);

            // 关键数据：'E' 这个 region_code 在两个国家都有。
            // 只按 region_code 连的话，CN 的订单会同时匹配到 JP 的「关东」——
            // 结果行数翻倍、区域名串味。复合键才能区分。
            s.execute("""
                    INSERT INTO dim_regions VALUES
                      ('E', 'CN', '华东'),
                      ('N', 'CN', '华北'),
                      ('E', 'JP', '关东')
                    """);
            s.execute("""
                    INSERT INTO fact_orders VALUES
                      ('o1', 'E', 'CN', 100.00),
                      ('o2', 'E', 'CN',  50.00),
                      ('o3', 'N', 'CN',  30.00),
                      ('o4', 'E', 'JP',  70.00)
                    """);
            // o1 有两条明细 —— 复合键的意义就在这里
            s.execute("""
                    INSERT INTO fact_order_lines VALUES
                      ('o1', 1, 2), ('o1', 2, 3), ('o2', 1, 1), ('o3', 1, 4), ('o4', 1, 5)
                    """);
        }
    }

    public static void createSchemaForDoris(Connection conn) throws SQLException {
        try (Statement s = conn.createStatement()) {
            dropAll(s);

            s.execute("""
                    CREATE TABLE dim_regions (
                      region_code  VARCHAR(8)  NOT NULL,
                      country_code VARCHAR(8)  NOT NULL,
                      region_name  VARCHAR(32) NOT NULL
                    ) UNIQUE KEY(region_code, country_code)
                    DISTRIBUTED BY HASH(region_code) BUCKETS 1
                    PROPERTIES ("replication_num" = "1")
                    """);
            s.execute("""
                    CREATE TABLE fact_orders (
                      order_id     VARCHAR(16) NOT NULL,
                      region_code  VARCHAR(8)  NOT NULL,
                      country_code VARCHAR(8)  NOT NULL,
                      amount       DECIMAL(10,2) NOT NULL
                    ) UNIQUE KEY(order_id)
                    DISTRIBUTED BY HASH(order_id) BUCKETS 1
                    PROPERTIES ("replication_num" = "1")
                    """);
            s.execute("""
                    CREATE TABLE fact_order_lines (
                      order_id VARCHAR(16) NOT NULL,
                      line_no  INT         NOT NULL,
                      qty      INT         NOT NULL
                    ) UNIQUE KEY(order_id, line_no)
                    DISTRIBUTED BY HASH(order_id) BUCKETS 1
                    PROPERTIES ("replication_num" = "1")
                    """);

            for (String t : new String[]{"dim_regions", "fact_orders", "fact_order_lines"}) {
                waitForTable(conn, t);
            }

            s.execute("""
                    INSERT INTO dim_regions VALUES
                      ('E', 'CN', '华东'), ('N', 'CN', '华北'), ('E', 'JP', '关东')
                    """);
            s.execute("""
                    INSERT INTO fact_orders VALUES
                      ('o1', 'E', 'CN', 100.00), ('o2', 'E', 'CN', 50.00),
                      ('o3', 'N', 'CN', 30.00), ('o4', 'E', 'JP', 70.00)
                    """);
            s.execute("""
                    INSERT INTO fact_order_lines VALUES
                      ('o1', 1, 2), ('o1', 2, 3), ('o2', 1, 1), ('o3', 1, 4), ('o4', 1, 5)
                    """);
        }
    }

    private static void dropAll(Statement s) throws SQLException {
        s.execute("DROP TABLE IF EXISTS fact_order_lines");
        s.execute("DROP TABLE IF EXISTS fact_orders");
        s.execute("DROP TABLE IF EXISTS dim_regions");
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
     * Ossie 模型：两处复合键。
     *
     * <p>注意 {@code order_to_region} 是**两列**连接：
     * {@code (region_code, country_code)}。只按 region_code 连的话，
     * 不同国家的同名区域编码会串。
     */
    public static final String MODEL = """
            version: "0.3.0.dev0"
            name: composite_key_fixture
            datasets:
              - name: order_lines
                source: fact_order_lines
                primary_key: [order_id, line_no]
                fields:
                  - name: order_id
                    expression: {sql: order_id}
                  - name: line_no
                    expression: {sql: line_no}
                    datatype: Integer
                  - name: qty
                    expression: {sql: qty}
                    datatype: Integer
                metrics:
                  - name: line_qty
                    expression: {sql: SUM(qty)}
                    datatype: Integer
              - name: orders
                source: fact_orders
                primary_key: [order_id]
                fields:
                  - name: order_id
                    expression: {sql: order_id}
                  - name: region_code
                    expression: {sql: region_code}
                  - name: country_code
                    expression: {sql: country_code}
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
                metrics:
                  - name: revenue
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
              - name: regions
                source: dim_regions
                primary_key: [region_code, country_code]
                fields:
                  - name: region_code
                    expression: {sql: region_code}
                  - name: country_code
                    expression: {sql: country_code}
                  - name: region_name
                    expression: {sql: region_name}
                    datatype: String
            relationships:
              # 单列复合主键的外键：明细 → 订单
              - name: line_to_order
                from: order_lines
                to: orders
                from_columns: [order_id]
                to_columns: [order_id]
                cardinality: ManyToOne
              # 真正的复合键：两列
              - name: order_to_region
                from: orders
                to: regions
                from_columns: [region_code, country_code]
                to_columns: [region_code, country_code]
                cardinality: ManyToOne
            """;

    // ── 手写的正确 SQL ──

    /** 按区域汇总营收。join 必须同时带 country_code —— 否则跨国的区域编码会串。 */
    public static final String EXPECTED_REVENUE_BY_REGION = """
            SELECT r.region_name AS region_name, SUM(o.amount) AS revenue
            FROM fact_orders o
            JOIN dim_regions r
              ON o.region_code = r.region_code AND o.country_code = r.country_code
            GROUP BY r.region_name
            """;

    /** 按区域汇总明细数量。三跳：lines → orders → regions。 */
    public static final String EXPECTED_QTY_BY_REGION = """
            SELECT r.region_name AS region_name, SUM(l.qty) AS line_qty
            FROM fact_order_lines l
            JOIN fact_orders o ON l.order_id = o.order_id
            JOIN dim_regions r
              ON o.region_code = r.region_code AND o.country_code = r.country_code
            GROUP BY r.region_name
            """;

    /** 分治聚合：营收与明细各在自己的粒度聚合。 */
    public static final String EXPECTED_REVENUE_AND_QTY_BY_REGION = """
            WITH rev AS (
              SELECT r.region_name AS region_name, SUM(o.amount) AS revenue
              FROM fact_orders o
              JOIN dim_regions r
                ON o.region_code = r.region_code AND o.country_code = r.country_code
              GROUP BY r.region_name
            ),
            qty AS (
              SELECT r.region_name AS region_name, SUM(l.qty) AS line_qty
              FROM fact_order_lines l
              JOIN fact_orders o ON l.order_id = o.order_id
              JOIN dim_regions r
                ON o.region_code = r.region_code AND o.country_code = r.country_code
              GROUP BY r.region_name
            )
            SELECT rev.region_name AS region_name, rev.revenue AS revenue, qty.line_qty AS line_qty
            FROM rev
            JOIN qty ON rev.region_name = qty.region_name
            """;
}
