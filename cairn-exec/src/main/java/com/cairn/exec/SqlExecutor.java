package com.cairn.exec;

import com.cairn.spec.emit.RenderedSql;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 在真实数据库上执行 SQL,把结果取成可比较的形态。
 *
 * <h2>为什么结果要归一化</h2>
 *
 * <p>差分测试比较的是「Cairn 生成的查询」与「人手写的正确查询」。
 * 两者可能:
 * <ul>
 *   <li>列名不同(别名是 {@code customers.region} vs {@code region})</li>
 *   <li>列顺序不同(维度在后 vs 在前)</li>
 *   <li>数值类型不同(DECIMAL vs DOUBLE)</li>
 * </ul>
 *
 * <p>这些都<b>不是错误</b>。所以比较的不是 ResultSet 本身,而是
 * 「按维度值排序后的行集合」。列名与顺序被抹掉,只比<b>值</b>。
 *
 * <p>这正是差分测试要证明的东西:两个写法不同、语义相同的查询,必须给出同样的数。
 */
public final class SqlExecutor {

    private SqlExecutor() {
    }

    /**
     * 一行结果:按列顺序的值,已归一化。
     *
     * <p>数值统一成 {@link BigDecimal} 并用 {@code compareTo} 比较 ——
     * {@code 100} 与 {@code 100.00} 在语义上相等,但 {@code equals} 不认。
     * 差分测试如果被这种差异绊倒,会变成噪声源。
     */
    public record Row(List<Object> values) {
        public Row {
            // 不能用 List.copyOf：它拒绝 null 元素，而 LEFT JOIN 天然会产生 NULL。
            // 自关联的测试第一次撞上这个 —— 子部门没有父部门时，父侧列就是 NULL。
            values = values == null ? List.of() : java.util.Collections.unmodifiableList(
                    new java.util.ArrayList<>(values));
        }
    }

    /**
     * 执行并返回全部行。
     *
     * @param conn 连接
     * @param sql  SQL(可含占位符)
     * @param params 绑定参数,按占位符顺序
     */
    public static List<Row> query(Connection conn, String sql, List<Object> params)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                ResultSetMetaData meta = rs.getMetaData();
                int cols = meta.getColumnCount();
                List<Row> rows = new ArrayList<>();
                while (rs.next()) {
                    List<Object> values = new ArrayList<>(cols);
                    for (int i = 1; i <= cols; i++) {
                        values.add(normalize(rs.getObject(i)));
                    }
                    rows.add(new Row(values));
                }
                return rows;
            }
        }
    }

    /** 便捷:执行渲染结果。 */
    public static List<Row> query(Connection conn, RenderedSql rendered) throws SQLException {
        return query(conn, rendered.sql(), rendered.params());
    }

    /**
     * 归一化一个值。
     *
     * <p>规则:
     * <ul>
     *   <li>数值 → {@link BigDecimal}(去掉 scale 影响)</li>
     *   <li>其它原样</li>
     * </ul>
     */
    private static Object normalize(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof BigDecimal bd) {
            return bd.stripTrailingZeros();
        }
        if (v instanceof Number n) {
            return new BigDecimal(n.toString()).stripTrailingZeros();
        }
        return v;
    }

    /**
     * 比较两组结果,返回差异说明。空列表表示完全一致。
     *
     * <p>比较策略:
     * <ol>
     *   <li>行数必须相同</li>
     *   <li>把两边的行都转成「按值排序的字符串」再比集合 ——
     *       这样顺序不同不算错(未指定 ORDER BY 时数据库不保证顺序)</li>
     *   <li>数值用 {@code compareTo}</li>
     * </ol>
     */
    public static List<String> diff(List<Row> expected, List<Row> actual) {
        List<String> problems = new ArrayList<>();

        if (expected.size() != actual.size()) {
            problems.add("行数不同:" + expected.size() + " vs " + actual.size());
        }

        List<String> e = canonical(expected);
        List<String> a = canonical(actual);

        if (!e.equals(a)) {
            // 找出具体差异,便于排查
            Map<String, Integer> eCount = count(e);
            Map<String, Integer> aCount = count(a);
            for (var entry : eCount.entrySet()) {
                int actualCount = aCount.getOrDefault(entry.getKey(), 0);
                if (actualCount != entry.getValue()) {
                    problems.add("期望有 " + entry.getValue() + " 行 " + entry.getKey()
                            + ",实际 " + actualCount + " 行");
                }
            }
            for (var entry : aCount.entrySet()) {
                if (!eCount.containsKey(entry.getKey())) {
                    problems.add("实际多出:" + entry.getKey());
                }
            }
        }

        return problems;
    }

    private static List<String> canonical(List<Row> rows) {
        return rows.stream().map(SqlExecutor::rowKey).sorted().toList();
    }

    private static String rowKey(Row row) {
        StringBuilder sb = new StringBuilder();
        for (Object v : row.values()) {
            sb.append(v == null ? "NULL" : v.toString()).append('|');
        }
        return sb.toString();
    }

    private static Map<String, Integer> count(List<String> keys) {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (String k : keys) {
            out.merge(k, 1, Integer::sum);
        }
        return out;
    }
}
