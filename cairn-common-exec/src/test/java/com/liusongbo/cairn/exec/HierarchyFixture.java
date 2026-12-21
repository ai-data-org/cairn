package com.liusongbo.cairn.exec;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 层级夹具：部门树 + 成本明细，验证 {@code IN_SUBTREE} / {@code IN_ANCESTORS}。
 *
 * <h2>数据设计（数字都是手算得出来的）</h2>
 *
 * <pre>
 * 部门树（parent_id 指向本表 dept_id）
 *   d1 总部        root       d2 的父
 *   d2 技术体系    parent=d1
 *   d3 研发部      parent=d2
 *   d5 研发一部    parent=d3
 *   d4 华东分部    parent=d1
 *   d9 已注销      parent=null   （没有成本，用来验证「不相关的不进来」）
 *   sz 自环        parent=sz     （parent 指向自己：递归必须靠 UNION 去重终止）
 *
 * 成本（每行一个部门）
 *   d1 100 / d2 50 / d3 30 / d5 10 / d4 20
 *
 * 于是：
 *   d2 子树  = {d2, d3, d5}                  成本 50+30+10 = 90
 *   d5 祖先  = {d5, d3, d2, d1}              成本 10+30+50+100 = 190
 *   d5 子树  = {d5}                           成本 10（叶子只含自己）
 *   d1 子树  = {d1, d2, d3, d5, d4}          成本 100+50+30+10+20 = 210
 *   sz 子树  = {sz}                          成本 0（自环：靠 UNION 去重终止）
 * </pre>
 *
 * <p>自环节点是刻意的：没有它，这段 SQL 的「靠 UNION 去重来终止」
 * 这个性质就从来没被验证过 —— 而它正是 ADR-0029 敢不用深度上限的前提。
 */
public final class HierarchyFixture {

    private HierarchyFixture() {
    }

    public static void createSchema(Connection conn) throws SQLException {
        try (Statement s = conn.createStatement()) {
            s.execute("DROP TABLE IF EXISTS dim_depts_tree");
            s.execute("DROP TABLE IF EXISTS fact_dept_costs");
            s.execute("""
                    CREATE TABLE dim_depts_tree (
                      dept_id   VARCHAR(16) PRIMARY KEY,
                      parent_id VARCHAR(16),
                      name      VARCHAR(32) NOT NULL
                    )
                    """);
            s.execute("""
                    CREATE TABLE fact_dept_costs (
                      id      INT PRIMARY KEY,
                      dept_id VARCHAR(16) NOT NULL,
                      amount  DECIMAL(10,2) NOT NULL
                    )
                    """);
            s.execute("""
                    INSERT INTO dim_depts_tree VALUES
                      ('d1', NULL, '总部'),
                      ('d2', 'd1', '技术体系'),
                      ('d3', 'd2', '研发部'),
                      ('d5', 'd3', '研发一部'),
                      ('d4', 'd1', '华东分部'),
                      ('d9', NULL, '已注销'),
                      ('sz', 'sz', '自环')
                    """);
            s.execute("""
                    INSERT INTO fact_dept_costs VALUES
                      (1, 'd1', 100.00),
                      (2, 'd2',  50.00),
                      (3, 'd3',  30.00),
                      (4, 'd5',  10.00),
                      (5, 'd4',  20.00)
                    """);
            createClosure(conn);
        }
    }

    /**
     * 预先展开的闭包表。
     *
     * <p>五对节点里手工算好每一对祖孙关系，**包含自反行**：每个节点都有一行
     * {@code (n, n)}。少了自反行，筛叶子会得到空集 —— 而那是闭包表最典型的
     * 错法，见 {@link com.liusongbo.cairn.spec.model.ClosureTable}。
     *
     * <pre>
     * d1 的子树 = d1 d2 d3 d5 d4
     * d2 的子树 = d2 d3 d5
     * d3 的子树 = d3 d5
     * d5 的子树 = d5
     * d4 的子树 = d4
     * d9 / sz 都是孤立节点，各自只有自反行
     * </pre>
     */
    private static void createClosure(java.sql.Connection conn) throws java.sql.SQLException {
        try (Statement s = conn.createStatement()) {
            s.execute("DROP TABLE IF EXISTS dept_closure");
            s.execute("""
                    CREATE TABLE dept_closure (
                      ancestor   VARCHAR(16) NOT NULL,
                      descendant VARCHAR(16) NOT NULL
                    )
                    """);
            s.execute("""
                    INSERT INTO dept_closure VALUES
                      ('d1','d1'), ('d1','d2'), ('d1','d3'), ('d1','d5'), ('d1','d4'),
                      ('d2','d2'), ('d2','d3'), ('d2','d5'),
                      ('d3','d3'), ('d3','d5'),
                      ('d4','d4'),
                      ('d5','d5'),
                      ('d9','d9'),
                      ('sz','sz')
                    """);
        }
    }

    public static void createSchemaForDoris(Connection conn) throws SQLException {
        try (Statement s = conn.createStatement()) {
            s.execute("DROP TABLE IF EXISTS fact_dept_costs");
            s.execute("DROP TABLE IF EXISTS dept_closure");
            s.execute("DROP TABLE IF EXISTS dim_depts_tree");
            s.execute("""
                    CREATE TABLE dim_depts_tree (
                      dept_id   VARCHAR(16) NOT NULL,
                      parent_id VARCHAR(16) NULL,
                      name      VARCHAR(32) NOT NULL
                    ) UNIQUE KEY(dept_id)
                    DISTRIBUTED BY HASH(dept_id) BUCKETS 1
                    PROPERTIES ("replication_num" = "1")
                    """);
            s.execute("""
                    INSERT INTO dim_depts_tree VALUES
                      ('d1', NULL, '总部'),
                      ('d2', 'd1', '技术体系'),
                      ('d3', 'd2', '研发部'),
                      ('d5', 'd3', '研发一部'),
                      ('d4', 'd1', '华东分部'),
                      ('d9', NULL, '已注销'),
                      ('sz', 'sz', '自环')
                    """);
            s.execute("""
                    CREATE TABLE fact_dept_costs (
                      id      INT NOT NULL,
                      dept_id VARCHAR(16) NOT NULL,
                      amount  DECIMAL(10,2) NOT NULL
                    ) UNIQUE KEY(id)
                    DISTRIBUTED BY HASH(id) BUCKETS 1
                    PROPERTIES ("replication_num" = "1")
                    """);
            s.execute("""
                    INSERT INTO fact_dept_costs VALUES
                      (1, 'd1', 100.00), (2, 'd2', 50.00), (3, 'd3', 30.00),
                      (4, 'd5', 10.00), (5, 'd4', 20.00)
                    """);
            s.execute("""
                    CREATE TABLE dept_closure (
                      ancestor   VARCHAR(16) NOT NULL,
                      descendant VARCHAR(16) NOT NULL
                    ) UNIQUE KEY(ancestor, descendant)
                    DISTRIBUTED BY HASH(ancestor) BUCKETS 1
                    PROPERTIES ("replication_num" = "1")
                    """);
            s.execute("""
                    INSERT INTO dept_closure VALUES
                      ('d1','d1'), ('d1','d2'), ('d1','d3'), ('d1','d5'), ('d1','d4'),
                      ('d2','d2'), ('d2','d3'), ('d2','d5'),
                      ('d3','d3'), ('d3','d5'),
                      ('d4','d4'), ('d5','d5'), ('d9','d9'), ('sz','sz')
                    """);
        }
    }

    /** 模型：一张层级维度表 + 一张事实表。 */
    public static final String MODEL = """
            version: "0.3.0.dev0"
            name: hierarchy_fixture
            datasets:
              - name: depts
                source: dim_depts_tree
                primary_key: [dept_id]
                fields:
                  - name: dept_id
                    expression: {sql: dept_id}
                    datatype: String
                  - name: parent_id
                    expression: {sql: parent_id}
                    datatype: String
                  - name: name
                    expression: {sql: name}
                    datatype: String
              - name: costs
                source: fact_dept_costs
                primary_key: [id]
                fields:
                  - name: id
                    expression: {sql: id}
                    datatype: Integer
                  - name: dept_id
                    expression: {sql: dept_id}
                    datatype: String
                  - name: amount
                    expression: {sql: amount}
                    datatype: Decimal
                metrics:
                  - name: total_cost
                    expression: {sql: SUM(amount)}
                    datatype: Decimal
            relationships:
              - name: cost_dept
                from: costs
                to: depts
                from_columns: [dept_id]
                to_columns: [dept_id]
                cardinality: ManyToOne
              - name: dept_parent
                from: depts
                to: depts
                from_columns: [parent_id]
                to_columns: [dept_id]
                cardinality: ManyToOne
                nonportable_extensions:
                  - vendor_name: cairn
                    data: {hierarchy: Dept}
            """;

    /**
     * 同一份模型，但层级边声明了闭包表。
     *
     * <p>留着 {@code hierarchy} 与父子列：闭包表是**替代路径**，不是另建一套模型。
     * 递归需要的信息一条都不少，只是查询时不用它。
     */
    public static final String MODEL_WITH_CLOSURE = MODEL.replace(
            "data: {hierarchy: Dept}",
            "data:\n"
                    + "                      hierarchy: Dept\n"
                    + "                      closure:\n"
                    + "                        table: dept_closure\n"
                    + "                        ancestor: ancestor\n"
                    + "                        descendant: descendant");

    // ── 手写的正确 SQL ──

    /** d2 子树（含 d2）的成本：50 + 30 + 10 = 90。 */
    public static final String EXPECTED_SUBTREE_D2 = """
            WITH RECURSIVE t(k) AS (
              SELECT dept_id FROM dim_depts_tree WHERE dept_id = 'd2'
              UNION
              SELECT c.dept_id FROM dim_depts_tree c JOIN t ON c.parent_id = t.k
            )
            SELECT SUM(f.amount) AS total_cost
            FROM fact_dept_costs f
            WHERE f.dept_id IN (SELECT k FROM t)
            """;

    /** d5 的祖先链（含 d5）的成本：10 + 30 + 50 + 100 = 190。 */
    public static final String EXPECTED_ANCESTORS_D5 = """
            WITH RECURSIVE t(k, up) AS (
              SELECT dept_id, parent_id FROM dim_depts_tree WHERE dept_id = 'd5'
              UNION
              SELECT p.dept_id, p.parent_id FROM dim_depts_tree p JOIN t ON p.dept_id = t.up
            )
            SELECT SUM(f.amount) AS total_cost
            FROM fact_dept_costs f
            WHERE f.dept_id IN (SELECT k FROM t)
            """;

    /** d1 子树会走到自环节点 —— 这段证明递归在环上能终止且不重复计。 */
    public static final String EXPECTED_SUBTREE_D1 = """
            WITH RECURSIVE t(k) AS (
              SELECT dept_id FROM dim_depts_tree WHERE dept_id = 'd1'
              UNION
              SELECT c.dept_id FROM dim_depts_tree c JOIN t ON c.parent_id = t.k
            )
            SELECT SUM(f.amount) AS total_cost
            FROM fact_dept_costs f
            WHERE f.dept_id IN (SELECT k FROM t)
            """;
}
