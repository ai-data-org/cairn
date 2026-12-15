package com.liusongbo.cairn.web.audit;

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
 * <h2>连接从哪来</h2>
 *
 * <p>从 {@link javax.sql.DataSource} 按需取 —— 不是持有一条长连接。
 *
 * <p>持有一条长连接有三个问题：
 * <ol>
 *   <li><b>并发写会串行化。</b>同一个 {@link Connection} 上的
 *       {@code PreparedStatement} 是阻塞的，高并发时审计成为瓶颈</li>
 *   <li><b>连接断了就永久失效。</b>数据库重启、网络闪断之后，
 *       这条连接再也用不了，而代码里没有人会重新建它 ——
 *       表现是「审计从某一刻起全部丢失」，且没人发现</li>
 *   <li><b>没法利用连接池的失效检测。</b>池会主动换掉坏连接，
 *       自己持有的不会</li>
 * </ol>
 *
 * @param dataSource 审计库的数据源。**必须是池化的**，
 *                   否则上面的第 1 个问题依然存在
 */
public final class JdbcAuditSink implements AuditSink {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(JdbcAuditSink.class);

    /**
     * 建表语句。
     *
     * <p>用 {@code TEXT} 而不是 {@code JSON}：后者在 MySQL 5.7 之前没有，
     * 而审计表应当能在任何版本上建。内容的格式化交给写入方。
     */
    private static final String DDL = """
            CREATE TABLE IF NOT EXISTS cairn_audit (
              trace_id      VARCHAR(64)  NOT NULL COMMENT '请求标识。重放时用它定位',
              at_time       TIMESTAMP    NOT NULL COMMENT '发生时间',
              user_id       VARCHAR(128) NOT NULL COMMENT '主体',
              roles         VARCHAR(512) NULL     COMMENT '角色，逗号分隔',
              outcome       VARCHAR(16)  NOT NULL COMMENT '结论。COMPILED / REJECTED / EXECUTED / FAILED',
              reason        VARCHAR(48)  NULL     COMMENT '拒绝原因。仅 outcome=REJECTED 时有值',
              metrics       TEXT         NULL     COMMENT '查询的指标，逗号分隔',
              group_by      TEXT         NULL     COMMENT '查询的维度，逗号分隔',
              filter_fields TEXT         NULL     COMMENT '筛选字段名，逗号分隔。不含值 —— 值的敏感性无法判断',
              grain         VARCHAR(16)  NULL     COMMENT '时间粒度',
              sql_text      TEXT         NULL     COMMENT '编译产出的 SQL',
              params        TEXT         NULL     COMMENT '绑定参数。敏感字段的值已替换成 ***',
              row_count     INT          NULL     COMMENT '返回行数。仅 outcome=EXECUTED 时有值',
              truncated     BOOLEAN      NULL     COMMENT '是否因行数上限被截断',
              elapsed_ms    BIGINT       NULL     COMMENT '耗时（毫秒）',
              error_msg     VARCHAR(512) NULL     COMMENT '内部错误摘要。不含堆栈',
              PRIMARY KEY (trace_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
              COMMENT='查询审计。只记意图与事实，不记返回数据（ADR-0009）'
            """;

    private static final String INSERT = """
            INSERT INTO cairn_audit
              (trace_id, at_time, user_id, roles, outcome, reason,
               metrics, group_by, filter_fields, grain,
               sql_text, params, row_count, truncated, elapsed_ms, error_msg)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private final javax.sql.DataSource dataSource;
    private final Set<String> sensitiveFields;
    private final int maxSqlLength;
    private final int maxParamLength;

    public JdbcAuditSink(javax.sql.DataSource dataSource, Set<String> sensitiveFields) {
        this(dataSource, sensitiveFields, 8000, 2000);
    }

    public JdbcAuditSink(javax.sql.DataSource dataSource, Set<String> sensitiveFields,
                         int maxSqlLength, int maxParamLength) {
        if (dataSource == null) {
            throw new IllegalArgumentException("审计数据源不能为空");
        }
        this.dataSource = dataSource;
        this.sensitiveFields = sensitiveFields == null ? Set.of() : Set.copyOf(sensitiveFields);
        this.maxSqlLength = maxSqlLength;
        this.maxParamLength = maxParamLength;
    }

    /**
     * 建表。幂等，启动时调一次。
     *
     * <p>从池里借一条连接建完就还 —— 不占用。
     */
    public void ensureTable() throws SQLException {
        try (Connection conn = dataSource.getConnection();
             Statement s = conn.createStatement()) {
            s.execute(DDL);
        }
    }

    /**
     * 写一条，失败时抛 {@link SQLException}。
     *
     * <p>供启动期与用例使用。接口要求的 {@link #record} 是吞异常的版本。
     */
    public void recordOrThrow(AuditRecord r) throws SQLException {
        // 借连接 → 写 → 还。连接由池管理生命周期，
        // 断了池会换一条，不需要这里操心。
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(INSERT)) {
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
            log.error("审计写入失败 trace={} user={}：{} —— 这一条审计丢失，"
                    + "请检查审计库可用性", r.traceId(), r.userId(), e.getMessage());
        } catch (RuntimeException e) {
            log.error("审计写入内部错误 trace={}", r.traceId(), e);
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
