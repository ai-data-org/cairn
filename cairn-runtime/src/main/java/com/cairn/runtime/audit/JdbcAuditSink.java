package com.cairn.runtime.audit;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 写到数据库表的审计。
 *
 * <h2>参数脱敏</h2>
 *
 * <p>参数里可能含敏感值：{@code WHERE phone = '13812345678'}。
 * 即使审计表不存返回数据（ADR-0009），把手机号明文存进审计库
 * 也等于开了一个新的泄露面。
 *
 * <p>规则：**字段名**命中脱敏列表时，值替换成 {@code ***}。
 * 只按字段名判断，不按值猜 —— 按值猜（长度、数字形态）会
 * 既漏又误，而漏掉的那次可能正好是关键的那次。
 *
 * <h2>建表</h2>
 *
 * <p>{@link #ensureTable()} 幂等。服务启动时调一次。
 * 表结构刻意窄 —— 每行只存意图，不存数据。
 */
public final class JdbcAuditSink implements AuditSink {

    /**
     * 建表语句。
     *
     * <p>用 {@code TEXT} 而不是 {@code JSON}：后者在 MySQL 5.7 之前没有，
     * 而审计表应当能在任何版本上建。内容的格式化交给写入方。
     */
    private static final String DDL = """
            CREATE TABLE IF NOT EXISTS cairn_audit (
              trace_id    VARCHAR(64)  NOT NULL,
              at_time     TIMESTAMP    NOT NULL,
              user_id     VARCHAR(128) NOT NULL,
              roles       VARCHAR(512) NULL,
              outcome     VARCHAR(16)  NOT NULL,
              reason      VARCHAR(48)  NULL,
              metrics     TEXT         NULL,
              group_by    TEXT         NULL,
              filter_fields TEXT       NULL,
              grain       VARCHAR(16)  NULL,
              sql_text    TEXT         NULL,
              params      TEXT         NULL,
              row_count   INT          NULL,
              truncated   BOOLEAN      NULL,
              elapsed_ms  BIGINT       NULL,
              error_msg   VARCHAR(512) NULL,
              PRIMARY KEY (trace_id)
            )
            """;

    private static final String INSERT = """
            INSERT INTO cairn_audit
              (trace_id, at_time, user_id, roles, outcome, reason,
               metrics, group_by, filter_fields, grain,
               sql_text, params, row_count, truncated, elapsed_ms, error_msg)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private final Connection conn;
    private final Set<String> sensitiveFields;
    private final int maxSqlLength;
    private final int maxParamLength;

    public JdbcAuditSink(Connection conn, Set<String> sensitiveFields) {
        this(conn, sensitiveFields, 8000, 2000);
    }

    public JdbcAuditSink(Connection conn, Set<String> sensitiveFields,
                         int maxSqlLength, int maxParamLength) {
        this.conn = conn;
        this.sensitiveFields = sensitiveFields == null ? Set.of() : Set.copyOf(sensitiveFields);
        this.maxSqlLength = maxSqlLength;
        this.maxParamLength = maxParamLength;
    }

    /** 建表。幂等，启动时调一次。 */
    public void ensureTable() throws SQLException {
        try (Statement s = conn.createStatement()) {
            s.execute(DDL);
        }
    }

    /**
     * 写一条。
     *
     * <p>{@link #recordQuietly} 才是接口要求的不抛异常版本 ——
     * 这个方法会抛 {@link SQLException}，供调用方在启动期或用例里使用。
     */
    public void recordOrThrow(AuditRecord r) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(INSERT)) {
            ps.setString(1, r.traceId());
            ps.setTimestamp(2, java.sql.Timestamp.from(r.at()));
            ps.setString(3, r.userId());
            ps.setString(4, join(r.roles()));
            ps.setString(5, r.outcome().name());
            ps.setString(6, r.reason());
            AuditRecord.QueryIntent q = r.query();
            if (q == null) {
                for (int i = 7; i <= 10; i++) {
                    ps.setString(i, null);
                }
            } else {
                ps.setString(7, join(q.metrics()));
                ps.setString(8, join(q.groupBy()));
                ps.setString(9, join(q.filterFields()));
                ps.setString(10, q.grain());
            }
            ps.setString(11, truncate(r.sql(), maxSqlLength));
            ps.setString(12, truncate(formatParams(r), maxParamLength));
            if (r.rowCount() == null) {
                ps.setNull(13, java.sql.Types.INTEGER);
                ps.setNull(14, java.sql.Types.BOOLEAN);
            } else {
                ps.setInt(13, r.rowCount());
                ps.setBoolean(14, r.truncated());
            }
            ps.setLong(15, r.elapsedMs());
            ps.setString(16, truncate(r.error(), 512));
            ps.executeUpdate();
        }
    }

    /**
     * 接口要求的方法：**吞掉所有异常**。
     *
     * <p>见 {@link AuditSink} 的注释：审计写失败不该让查询返回 500。
     * 但失败要报警 —— 这里打到 stderr，让日志收集能捞到。
     */
    @Override
    public void record(AuditRecord r) {
        try {
            recordOrThrow(r);
        } catch (SQLException e) {
            System.err.println("[AUDIT-FAIL] 审计写入失败 trace=" + r.traceId()
                    + " user=" + r.userId() + ":" + e.getMessage()
                    + " —— 这一条审计丢失，请检查审计库可用性");
        } catch (RuntimeException e) {
            System.err.println("[AUDIT-FAIL] 审计写入内部错误 trace=" + r.traceId()
                    + ":" + e);
        }
    }

    // ────────────────────────────────────────────────────────

    /**
     * 格式化参数并脱敏。
     *
     * <p>参数与筛选字段按顺序对应（见 {@code Cairn.compile} 里
     * 「策略条件先、调用方条件后」的合并顺序）。
     *
     * <p>脱敏规则：字段名命中 {@code sensitiveFields} → {@code ***}。
     * **按字段名，不按值** —— 见类注释。
     */
    private String formatParams(AuditRecord r) {
        List<Object> params = r.params();
        if (params.isEmpty()) {
            return null;
        }
        List<String> fields = r.query() == null ? List.of() : r.query().filterFields();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            // 字段名不可靠时（参数比字段多），保守地脱敏 ——
            // 宁可多脱一次，也不要漏。
            String field = i < fields.size() ? fields.get(i) : null;
            boolean sensitive = field == null || hitSensitive(field);
            sb.append(sensitive ? "***" : String.valueOf(params.get(i)));
        }
        return sb.toString();
    }

    private boolean hitSensitive(String field) {
        String f = field.toLowerCase(java.util.Locale.ROOT);
        int dot = f.lastIndexOf('.');
        String bare = dot >= 0 ? f.substring(dot + 1) : f;
        for (String s : sensitiveFields) {
            if (f.equals(s.toLowerCase(java.util.Locale.ROOT))
                    || bare.equals(s.toLowerCase(java.util.Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static String join(java.util.Collection<String> c) {
        return c == null || c.isEmpty() ? null : String.join(",", c);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max) + "…[截断]";
    }
}
