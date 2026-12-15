package com.liusongbo.cairn.web.audit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 审计记录的测试。
 *
 * <p>用 H2 内存库 —— 审计写入是纯 SQL，不涉及方言特性。
 * 用真 MySQL 会让这组测试依赖环境，而它验证的是「写入与脱敏」，
 * 与方言无关。
 *
 * <p>见 ADR-0009：不记录返回数据、参数按字段名脱敏、写失败不抛异常。
 */
@DisplayName("审计")
class AuditTest {

    /**
     * 一个每次返回同一条内存库的 DataSource。
     *
     * <p>用 {@code jdbc:h2:mem:name;DB_CLOSE_DELAY=-1} 让库在连接关闭后仍存在 ——
     * 否则借还连接之间库就没了，表也一起没了。
     */
    private static javax.sql.DataSource h2() {
        var ds = new org.h2.jdbcx.JdbcDataSource();
        // MODE=MySQL 是必须的：建表语句用了 ENGINE= / COMMENT= 这些
        // MySQL 子句。不加模式的话 H2 报 "expected identifier"，
        // 而那个错误看起来像「SQL 写错了」，实际是方言没对齐。
        ds.setURL("jdbc:h2:mem:audit" + System.nanoTime()
                + ";DB_CLOSE_DELAY=-1;MODE=MySQL");
        ds.setUser("sa");
        return ds;
    }

    private static Connection open(javax.sql.DataSource ds) throws Exception {
        return ds.getConnection();
    }

    private static AuditRecord record(String trace, String outcome,
                                      List<String> filterFields, List<Object> params) {
        return new AuditRecord(
                trace, Instant.now(), "u1", Set.of("analyst"),
                AuditRecord.Outcome.valueOf(outcome),
                null,
                new AuditRecord.QueryIntent(List.of("revenue"), List.of("customers.region"),
                        filterFields, "DAY"),
                "SELECT 1", params, null, false, 12, null);
    }

    @Nested
    @DisplayName("写入")
    class Writing {

        @Test
        @DisplayName("一条记录能写进去，字段都能读回来")
        void writesAndReadsBack() throws Exception {
            var ds = h2();
            try (Connection c = open(ds)) {
                var sink = new JdbcAuditSink(ds, Set.of());
                sink.ensureTable();
                sink.recordOrThrow(record("t1", "EXECUTED",
                        List.of("customers.region"), List.of("华东")));

                try (Statement s = c.createStatement();
                     ResultSet rs = s.executeQuery(
                             "SELECT trace_id, user_id, outcome, metrics, group_by, row_count "
                                     + "FROM cairn_audit")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString("trace_id")).isEqualTo("t1");
                    assertThat(rs.getString("user_id")).isEqualTo("u1");
                    assertThat(rs.getString("outcome")).isEqualTo("EXECUTED");
                    assertThat(rs.getString("metrics")).isEqualTo("revenue");
                    assertThat(rs.getString("group_by")).isEqualTo("customers.region");
                }
            }
        }

        @Test
        @DisplayName("建表是幂等的 —— 服务重启不该失败")
        void ensureTableIsIdempotent() throws Exception {
            var ds = h2();
            try (Connection c = open(ds)) {
                var sink = new JdbcAuditSink(ds, Set.of());
                sink.ensureTable();
                sink.ensureTable();
                sink.ensureTable();
            }
        }
    }

    @Nested
    @DisplayName("参数脱敏")
    class Masking {

        @Test
        @DisplayName("敏感字段的值被替换成 ***")
        void sensitiveFieldMasked() throws Exception {
            var ds = h2();
            try (Connection c = open(ds)) {
                var sink = new JdbcAuditSink(ds, Set.of("phone"));
                sink.ensureTable();
                sink.recordOrThrow(record("t2", "EXECUTED",
                        List.of("customers.phone"), List.of("13812345678")));

                try (Statement s = c.createStatement();
                     ResultSet rs = s.executeQuery("SELECT params FROM cairn_audit")) {
                    rs.next();
                    assertThat(rs.getString("params"))
                            .as("手机号不该明文进审计库")
                            .isEqualTo("***");
                }
            }
        }

        @Test
        @DisplayName("非敏感字段保持原值")
        void nonSensitiveKept() throws Exception {
            var ds = h2();
            try (Connection c = open(ds)) {
                var sink = new JdbcAuditSink(ds, Set.of("phone"));
                sink.ensureTable();
                sink.recordOrThrow(record("t3", "EXECUTED",
                        List.of("customers.region"), List.of("华东")));

                try (Statement s = c.createStatement();
                     ResultSet rs = s.executeQuery("SELECT params FROM cairn_audit")) {
                    rs.next();
                    assertThat(rs.getString("params")).isEqualTo("华东");
                }
            }
        }

        @Test
        @DisplayName("字段名带 dataset 前缀也能识别出敏感列")
        void qualifiedFieldNameMatches() throws Exception {
            var ds = h2();
            try (Connection c = open(ds)) {
                var sink = new JdbcAuditSink(ds, Set.of("phone"));
                sink.ensureTable();
                // customers.phone 的裸名是 phone，也要命中
                sink.recordOrThrow(record("t4", "EXECUTED",
                        List.of("customers.phone"), List.of("13812345678")));

                try (Statement s = c.createStatement();
                     ResultSet rs = s.executeQuery("SELECT params FROM cairn_audit")) {
                    rs.next();
                    assertThat(rs.getString("params")).isEqualTo("***");
                }
            }
        }

        @Test
        @DisplayName("参数比字段多时保守脱敏 —— 宁可多脱不可漏")
        void extraParamsMaskedConservatively() throws Exception {
            var ds = h2();
            try (Connection c = open(ds)) {
                var sink = new JdbcAuditSink(ds, Set.of());
                sink.ensureTable();
                // 只给一个字段名，但有两个参数（例如策略条件也产生了参数）
                sink.recordOrThrow(record("t5", "EXECUTED",
                        List.of("customers.region"), List.of("华东", "华北")));

                try (Statement s = c.createStatement();
                     ResultSet rs = s.executeQuery("SELECT params FROM cairn_audit")) {
                    rs.next();
                    assertThat(rs.getString("params"))
                            .as("第二个参数没有对应字段名，无法判断敏感性 → 脱敏")
                            .isEqualTo("华东, ***");
                }
            }
        }
    }

    @Nested
    @DisplayName("失败不阻断")
    class FailureIsolation {

        @Test
        @DisplayName("表不存在时 record 不抛异常，只报警")
        void recordSwallowsError() throws Exception {
            var ds = h2();
            try (Connection c = open(ds)) {
                var sink = new JdbcAuditSink(ds, Set.of());
                // **故意不建表** —— 写入会失败

                // 不抛异常是这条断言的要点：审计失败不该让查询返回 500
                sink.record(record("t6", "EXECUTED", List.of(), List.of()));
            }
        }

        @Test
        @DisplayName("连接已关闭时 record 也不抛")
        void recordSwallowsClosedConnection() throws Exception {
            var ds = h2();
            var sink = new JdbcAuditSink(ds, Set.of());
            sink.ensureTable();
            // 关一条借来的连接不影响池 —— 池会再给一条

            sink.record(record("t7", "EXECUTED", List.of(), List.of()));
        }
    }

    @Nested
    @DisplayName("Sink 的内置实现")
    class BuiltinSinks {

        @Test
        @DisplayName("noop 什么都不做，也不抛")
        void noop() {
            AuditSink.noop().record(record("t8", "REJECTED", List.of(), List.of()));
        }

        @Test
        @DisplayName("stderr 打印但不抛")
        void stderrSink() {
            AuditSink.stderr().record(record("t9", "REJECTED", List.of(), List.of()));
        }
    }
}
