package com.liusongbo.cairn.exec;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 自关联夹具：验证同一张表 join 两次时别名与数字都对。
 *
 * <h2>数据设计</h2>
 *
 * <pre>
 * 部门（自关联：parent_id 指向本表的 dept_id）
 *   d1 总部      parent=null  预算 100
 *   d2 技术体系   parent=d1    预算  50
 *   d3 研发部     parent=d2    预算  30
 *   d4 华东分部   parent=d1    预算  20
 *
 * 按「父部门」汇总预算（即每个部门把预算记到它的上级）：
 *   总部作父：技术体系 50 + 华东分部 20 = 70
 *   技术体系作父：研发部 30
 *   （研发部与华东分部没有子部门）
 *
 * 关键：d3 与 d4 都挂在 d1 之外的不同父下 —— 如果 join 写成
 * self-join 但别名用错，会把子部门自己的预算也算进来。
 * </pre>
 */
public final class SelfJoinFixture {

    private SelfJoinFixture() {
    }

    public static void createSchema(Connection conn) throws SQLException {
        try (Statement s = conn.createStatement()) {
            s.execute("DROP TABLE IF EXISTS dim_depts");
            s.execute("""
                    CREATE TABLE dim_depts (
                      dept_id    VARCHAR(16) PRIMARY KEY,
                      parent_id  VARCHAR(16),
                      name       VARCHAR(32) NOT NULL,
                      budget     DECIMAL(10,2) NOT NULL
                    )
                    """);
            s.execute("""
                    INSERT INTO dim_depts VALUES
                      ('d1', NULL, '总部',    100.00),
                      ('d2', 'd1', '技术体系', 50.00),
                      ('d3', 'd2', '研发部',   30.00),
                      ('d4', 'd1', '华东分部', 20.00)
                    """);
        }
    }

    public static void createSchemaForDoris(Connection conn) throws SQLException {
        try (Statement s = conn.createStatement()) {
            s.execute("DROP TABLE IF EXISTS dim_depts");
            s.execute("""
                    CREATE TABLE dim_depts (
                      dept_id    VARCHAR(16) NOT NULL,
                      parent_id  VARCHAR(16) NULL,
                      name       VARCHAR(32) NOT NULL,
                      budget     DECIMAL(10,2) NOT NULL
                    ) UNIQUE KEY(dept_id)
                    DISTRIBUTED BY HASH(dept_id) BUCKETS 1
                    PROPERTIES ("replication_num" = "1")
                    """);
            waitForTable(conn, "dim_depts");
            s.execute("""
                    INSERT INTO dim_depts VALUES
                      ('d1', NULL, '总部',    100.00),
                      ('d2', 'd1', '技术体系', 50.00),
                      ('d3', 'd2', '研发部',   30.00),
                      ('d4', 'd1', '华东分部', 20.00)
                    """);
        }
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
     * Ossie 模型：一条自关联。
     *
     * <p>{@code dept_parent} 的 from 是子部门、to 是父部门：
     * 每个部门最多有一个父部门，所以是 ManyToOne。
     */
    public static final String MODEL = """
            version: "0.3.0.dev0"
            name: self_join_fixture
            datasets:
              - name: depts
                source: dim_depts
                primary_key: [dept_id]
                fields:
                  - name: dept_id
                    expression: {sql: dept_id}
                  - name: parent_id
                    expression: {sql: parent_id}
                  - name: name
                    expression: {sql: name}
                    datatype: String
                  - name: budget
                    expression: {sql: budget}
                    datatype: Decimal
                metrics:
                  - name: total_budget
                    expression: {sql: SUM(budget)}
                    datatype: Decimal
            relationships:
              - name: dept_parent
                from: depts
                to: depts
                from_columns: [parent_id]
                to_columns: [dept_id]
                cardinality: ManyToOne
            """;

    // ── 手写的正确 SQL ──

    /** 按父部门名称汇总子部门预算。self-join 的正确写法。 */
    public static final String EXPECTED_BUDGET_BY_PARENT = """
            SELECT parent.name AS name, SUM(child.budget) AS total_budget
            FROM dim_depts child
            JOIN dim_depts parent ON child.parent_id = parent.dept_id
            GROUP BY parent.name
            """;

    /** 按部门自己的名称汇总预算 —— 不需要 self-join，用于对照。 */
    public static final String EXPECTED_BUDGET_BY_SELF = """
            SELECT d.name AS name, SUM(d.budget) AS total_budget
            FROM dim_depts d
            GROUP BY d.name
            """;
}
