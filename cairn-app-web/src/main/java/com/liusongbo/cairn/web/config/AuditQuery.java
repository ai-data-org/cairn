package com.liusongbo.cairn.web.config;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 审计查询：给运维看的「谁在什么时候查了什么、结果如何」。
 *
 * <h2>为什么单独一个类</h2>
 *
 * <p>它要拼动态 WHERE（时间窗 + 用户 + 结论 + 关键字），
 * 而且要算聚合统计。独立出来后职责清晰，也便于单测。
 *
 * <h2>为什么不做「全文搜索」</h2>
 *
 * <p>审计表里最容易被误搜的是 {@code params} —— 那是筛选条件的**值**。
 * 让它可搜等于给了一个「按身份证号反查谁查过这个身份证号」的入口，
 * 而审计表本身应当只在合规场景下被有权限的人读。
 * 所以搜索只覆盖 {@code metrics} / {@code group_by} / {@code user_id}，
 * 不覆盖 {@code sql_text} 与 {@code params}。
 *
 * <p>这是一条**故意收窄**的决定，不是没做完。
 */
public final class AuditQuery {

    private final Connection conn;

    public AuditQuery(Connection conn) {
        this.conn = conn;
    }

    /** 是否配置了审计库连接。 */
    public boolean configured() {
        return conn != null;
    }

    /**
     * 一条审计记录。
     *
     * <p>**不含 {@code params} 的原始值** —— 只返回是否有参数。
     * 值的敏感性无法判断（见 ADR-0009），列表页不该展示它们。
     */
    public record Entry(
            String traceId,
            Instant at,
            String userId,
            List<String> roles,
            String outcome,
            String reason,
            List<String> metrics,
            List<String> groupBy,
            List<String> filterFields,
            String grain,
            Integer rowCount,
            Boolean truncated,
            Long elapsedMs,
            String errorMsg,
            String sqlText
    ) {
    }

    /** 一次查询的结果：总数 + 当前页 + 聚合统计。 */
    public record Page(
            List<Entry> entries,
            int total,
            int page,
            int size,
            Stats stats
    ) {
    }

    /**
     * 聚合统计。
     *
     * <p>{@code topReasons} 是「哪个拒绝原因最常见」——
     * 这是配置模型与策略时最直接的信号：FORBIDDEN 多说明策略没收紧到点上，
     * POLICY_MISCONFIGURED 多说明策略写错了。
     */
    public record Stats(
            Map<String, Integer> byOutcome,
            List<Count> topReasons,
            List<Count> topUsers,
            List<Count> topMetrics,
            /** 被拒次数最多的「用户 × 指标」组合。回答「谁最常撞墙」。 */
            List<Count> topDeniedShapes
    ) {
    }

    public record Count(String key, int count) {
    }

    /** 查询条件。全部可选，null / 空表示不限。 */
    public record Filter(
            int days,
            String userId,
            String outcome,
            String keyword,
            int page,
            int size
    ) {
        public Filter {
            days = Math.max(1, Math.min(days, 365));
            page = Math.max(1, page);
            size = Math.max(1, Math.min(size, 200));
            userId = blankToNull(userId);
            outcome = blankToNull(outcome);
            keyword = blankToNull(keyword);
        }

        private static String blankToNull(String s) {
            return s == null || s.isBlank() ? null : s.trim();
        }
    }

    public Page query(Filter f) throws SQLException {
        if (conn == null) {
            throw new IllegalStateException("审计库未配置");
        }
        Timestamp since = Timestamp.from(Instant.now().minus(Duration.ofDays(f.days())));

        // 条件与参数分开收集 —— 手拼字符串是这个文件里唯一可能出错的地方，
        // 所以每一段 WHERE 都必须是常量，只有 ? 是变量。
        StringBuilder where = new StringBuilder(" WHERE at_time >= ?");
        List<Object> args = new ArrayList<>();
        args.add(since);
        if (f.userId() != null) {
            where.append(" AND user_id = ?");
            args.add(f.userId());
        }
        if (f.outcome() != null) {
            where.append(" AND outcome = ?");
            args.add(f.outcome());
        }
        if (f.keyword() != null) {
            // 只搜「意图」列，不搜 sql_text / params。见类注释。
            where.append(" AND (metrics LIKE ? OR group_by LIKE ? OR user_id LIKE ?)");
            String like = "%" + f.keyword() + "%";
            args.add(like);
            args.add(like);
            args.add(like);
        }

        int total = count(where, args);

        List<Entry> entries = new ArrayList<>();
        String sql = """
                SELECT trace_id, at_time, user_id, roles, outcome, reason,
                       metrics, group_by, filter_fields, grain,
                       row_count, truncated, elapsed_ms, error_msg, sql_text
                FROM cairn_audit
                """ + where + """
                 ORDER BY at_time DESC
                 LIMIT ? OFFSET ?
                """;
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(f.size());
        pageArgs.add((f.page() - 1) * f.size());
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bind(ps, pageArgs);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    entries.add(map(rs));
                }
            }
        }

        return new Page(entries, total, f.page(), f.size(), stats(where, args));
    }

    private Stats stats(StringBuilder where, List<Object> args) throws SQLException {
        return new Stats(
                outcomeHistogram(where, args),
                top("reason", where, args, 8),
                top("user_id", where, args, 8),
                top("metrics", where, args, 8),
                deniedShapes(where, args));
    }

    private Map<String, Integer> outcomeHistogram(StringBuilder where, List<Object> args)
            throws SQLException {
        Map<String, Integer> out = new LinkedHashMap<>();
        String sql = "SELECT outcome, COUNT(*) FROM cairn_audit" + where
                + " GROUP BY outcome ORDER BY COUNT(*) DESC";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString(1), rs.getInt(2));
                }
            }
        }
        return out;
    }

    /**
     * 按某一列计数取前 N。
     *
     * <p>列名是**内部常量**，不接受外部输入 —— 这里的拼接不构成注入面。
     */
    private List<Count> top(String column, StringBuilder where, List<Object> args, int n)
            throws SQLException {
        List<Count> out = new ArrayList<>();
        String extra = switch (column) {
            case "reason" -> " AND reason IS NOT NULL";
            case "metrics" -> " AND metrics IS NOT NULL";
            default -> "";
        };
        String sql = "SELECT " + column + ", COUNT(*) AS n FROM cairn_audit"
                + where + extra
                + " GROUP BY " + column + " ORDER BY COUNT(*) DESC LIMIT ?";
        List<Object> a = new ArrayList<>(args);
        a.add(n);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bind(ps, a);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Count(rs.getString(1), rs.getInt(2)));
                }
            }
        }
        return out;
    }

    /**
     * 被拒最多的形状：谁 + 什么指标 + 什么原因。
     *
     * <p>三个维度合在一起才有用。只看 reason 会得到「FORBIDDEN 最多」——
     * 那不是信息，那是必然。而「sales 查 revenue 被拒 40 次」指向一件具体的事：
     * 要么该给他们权限，要么他们不该有这个入口。
     *
     * <p>只统计 REJECTED。FAILED 与 COMPILED 都不是权限问题。
     */
    private List<Count> deniedShapes(StringBuilder where, List<Object> args)
            throws SQLException {
        List<Count> out = new ArrayList<>();
        // CONCAT 而不是 ||：MySQL 里 || 默认是逻辑或
        String sql = "SELECT CONCAT(user_id, ' · ', COALESCE(metrics, '(无指标)'),"
                + " ' · ', COALESCE(reason, '(无原因)')) AS shape, COUNT(*) AS n"
                + " FROM cairn_audit" + where
                + " AND outcome = 'REJECTED'"
                + " GROUP BY shape ORDER BY COUNT(*) DESC LIMIT ?";
        List<Object> a = new ArrayList<>(args);
        a.add(10);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bind(ps, a);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Count(rs.getString(1), rs.getInt(2)));
                }
            }
        }
        return out;
    }

    private int count(StringBuilder where, List<Object> args) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM cairn_audit" + where)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private static void bind(PreparedStatement ps, List<Object> args) throws SQLException {
        for (int i = 0; i < args.size(); i++) {
            Object v = args.get(i);
            if (v instanceof Timestamp t) {
                ps.setTimestamp(i + 1, t);
            } else if (v instanceof Integer n) {
                ps.setInt(i + 1, n);
            } else {
                ps.setString(i + 1, String.valueOf(v));
            }
        }
    }

    private static Entry map(ResultSet rs) throws SQLException {
        Timestamp at = rs.getTimestamp("at_time");
        int rowCount = rs.getInt("row_count");
        boolean rowCountNull = rs.wasNull();
        boolean truncated = rs.getBoolean("truncated");
        boolean truncatedNull = rs.wasNull();
        long elapsed = rs.getLong("elapsed_ms");
        boolean elapsedNull = rs.wasNull();
        return new Entry(
                rs.getString("trace_id"),
                at == null ? null : at.toInstant(),
                rs.getString("user_id"),
                split(rs.getString("roles")),
                rs.getString("outcome"),
                rs.getString("reason"),
                split(rs.getString("metrics")),
                split(rs.getString("group_by")),
                split(rs.getString("filter_fields")),
                rs.getString("grain"),
                rowCountNull ? null : rowCount,
                truncatedNull ? null : truncated,
                elapsedNull ? null : elapsed,
                rs.getString("error_msg"),
                rs.getString("sql_text"));
    }

    private static List<String> split(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        return java.util.Arrays.stream(csv.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /**
     * 审计表在不在。
     *
     * <p>不在时界面要说「没接审计库」，不能说「没有记录」——
     * 后者会让人以为系统在正常记录而恰好没人查过。
     */
    public boolean available() {
        if (conn == null) {
            return false;
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM cairn_audit LIMIT 1");
             ResultSet rs = ps.executeQuery()) {
            return true;
        } catch (SQLException e) {
            return false;
        }
    }
}
