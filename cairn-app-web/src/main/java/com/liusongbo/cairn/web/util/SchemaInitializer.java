package com.liusongbo.cairn.web.util;

import com.baomidou.mybatisplus.extension.ddl.DdlScript;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

/**
 * Cairn 统一库的建表与幂等补列（ADR-0035）。
 *
 * <p>建表 SQL 走 MyBatis-Plus 的 {@link DdlScript}（基于 MyBatis ScriptRunner）；
 * 对老库缺失列用 JDBC {@link DatabaseMetaData} 判断后 {@code ALTER TABLE ADD COLUMN}——
 * 不用 {@code information_schema}，避免 MySQL 与 H2 的 schema 名大小写差异。
 */
public final class SchemaInitializer {

    private static final Logger log = LoggerFactory.getLogger(SchemaInitializer.class);

    /** 老库可能缺的列：表名、列名、列定义。全部幂等。 */
    private static final List<Column> LEGACY_COLUMNS = List.of(
            new Column("cairn_model", "deleted_at",
                    "TIMESTAMP NULL COMMENT '废弃时间。非空表示已删除'"),
            new Column("cairn_ontology", "deleted_at",
                    "TIMESTAMP NULL COMMENT '废弃时间。非空表示已删除'"),
            new Column("cairn_datasource", "pool_max_size",
                    "INT NULL COMMENT '连接池最大连接数；空=默认'"),
            new Column("cairn_datasource", "pool_min_idle",
                    "INT NULL COMMENT '连接池最小空闲连接数；空=默认'"),
            new Column("cairn_datasource", "pool_connection_timeout_ms",
                    "BIGINT NULL COMMENT '取连接最长等待（毫秒）；空=默认'"),
            new Column("cairn_datasource", "pool_idle_timeout_ms",
                    "BIGINT NULL COMMENT '空闲连接回收（毫秒）；空=默认'"),
            new Column("cairn_datasource", "pool_max_lifetime_ms",
                    "BIGINT NULL COMMENT '连接最大存活（毫秒）；空=默认'"),
            new Column("cairn_datasource", "password_enc",
                    "TEXT NULL COMMENT '加密后的数据源密码（AES-256-GCM 封装）'"),
            new Column("cairn_datasource", "password_alg",
                    "VARCHAR(32) NULL COMMENT '密码加密算法/提供者标识'"),
            new Column("cairn_datasource", "password_key_id",
                    "VARCHAR(128) NULL COMMENT '加密所用密钥标识'"),
            new Column("cairn_datasource", "password_updated_at",
                    "TIMESTAMP NULL COMMENT '密码最后修改时间'"),
            new Column("cairn_datasource", "rev",
                    "INT NULL DEFAULT 1 COMMENT '乐观锁版本号'"),
            new Column("cairn_datasource", "updated_by",
                    "VARCHAR(128) NULL COMMENT '最后修改人'"),
            new Column("cairn_datasource", "updated_at",
                    "TIMESTAMP NULL DEFAULT CURRENT_TIMESTAMP COMMENT '最后修改时间'"),
            new Column("cairn_datasource", "deleted_at",
                    "TIMESTAMP NULL COMMENT '废弃时间。非空表示已删除'"),
            new Column("cairn_access_policy", "fallback",
                    "VARCHAR(16) NULL DEFAULT 'deny' COMMENT '没有规则命中时的默认判定'"));

    private SchemaInitializer() {
    }

    /** 幂等建表 + 补列。 */
    public static void ensureSchema(DataSource dataSource) throws SQLException, IOException {
        String ddl;
        try (var in = SchemaInitializer.class.getResourceAsStream("/cairn-schema.sql")) {
            if (in == null) {
                throw new IOException("找不到 /cairn-schema.sql");
            }
            ddl = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        try {
            // DdlScript 默认 autoCommit=false；自动提交关闭时 MySQL 的 DDL 会隐式提交，
            // 这里显式 autoCommit=true，让每条语句立刻生效、失败能被调用方看到。
            DdlScript script = new DdlScript(dataSource);
            try (Reader reader = new java.io.StringReader(ddl)) {
                script.scriptRunner(sr -> {
                    sr.setAutoCommit(true);
                    // ScriptRunner 默认把每条 SQL 打到 System.out ——
                    // 在 MCP stdio 模式下那会污染协议通道，这里静音。
                    sr.setLogWriter(new java.io.PrintWriter(java.io.Writer.nullWriter()));
                }).run(reader);
            }
        } catch (Exception e) {
            if (e instanceof SQLException se) {
                throw se;
            }
            throw new SQLException("执行 cairn-schema.sql 失败：" + e.getMessage(), e);
        }

        try (Connection conn = dataSource.getConnection()) {
            for (Column c : LEGACY_COLUMNS) {
                try {
                    addColumnIfMissing(conn, c.table(), c.column(), c.definition());
                } catch (SQLException e) {
                    // 并发启动时两个实例可能同时补同一列：后到的拿到的重复列错误
                    // 说明列已经在了。只吞「列已存在」，其它错误照抛。
                    if (isDuplicateColumn(e)) {
                        log.debug("列 {}.{} 已存在，跳过补列", c.table(), c.column());
                        continue;
                    }
                    throw e;
                }
            }
        }
    }

    /**
     * 幂等补列：用 JDBC 元数据判断列在不在，不在才 ALTER。
     *
     * <p>不靠「试一下失败就忽略」—— 那会把锁超时、权限不足也当成列已存在。
     */
    static void addColumnIfMissing(Connection conn, String table, String column,
                                   String definition) throws SQLException {
        DatabaseMetaData meta = conn.getMetaData();
        if (hasColumn(meta, table, column)) {
            return;
        }
        try (Statement st = conn.createStatement()) {
            st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
        }
    }

    private static boolean isDuplicateColumn(SQLException e) {
        String msg = e.getMessage();
        if (msg == null) {
            return false;
        }
        String m = msg.toLowerCase(java.util.Locale.ROOT);
        return m.contains("duplicate column") || m.contains("already exists")
                || m.contains("duplicate field");
    }

    private static boolean hasColumn(DatabaseMetaData meta, String table, String column)
            throws SQLException {
        // 不同数据库对表名大小写与 schema 的处理不同（MySQL 小写、H2 默认大写），
        // 三种写法都查一遍再按列名大小写不敏感比较。
        for (String candidate : java.util.List.of(
                table, table.toUpperCase(java.util.Locale.ROOT),
                table.toLowerCase(java.util.Locale.ROOT))) {
            try (ResultSet rs = meta.getColumns(null, null, candidate, null)) {
                while (rs.next()) {
                    String foundTable = rs.getString("TABLE_NAME");
                    if (foundTable != null && !foundTable.equalsIgnoreCase(table)) {
                        continue;
                    }
                    if (column.equalsIgnoreCase(rs.getString("COLUMN_NAME"))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private record Column(String table, String column, String definition) {
    }
}
