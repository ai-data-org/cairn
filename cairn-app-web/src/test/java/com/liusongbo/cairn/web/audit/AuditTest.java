package com.liusongbo.cairn.web.audit;

import com.liusongbo.cairn.web.config.TestRepositories;
import com.liusongbo.cairn.web.entity.CairnAudit;
import com.liusongbo.cairn.web.mapper.CairnAuditMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 审计记录的测试（MyBatis-Plus 版）。见 ADR-0009：
 * 不记录返回数据、参数按字段名脱敏、写失败不抛异常。
 */
@DisplayName("审计")
class AuditTest {

    private static javax.sql.DataSource h2() {
        var ds = new org.h2.jdbcx.JdbcDataSource();
        ds.setURL("jdbc:h2:mem:audit" + System.nanoTime()
                + ";DB_CLOSE_DELAY=-1;MODE=MySQL");
        ds.setUser("sa");
        return ds;
    }

    private static CairnAuditMapper mapper(javax.sql.DataSource ds) {
        return TestRepositories.session(ds).getMapper(CairnAuditMapper.class);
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
        void writesAndReadsBack() {
            var ds = h2();
            TestRepositories.initSchema(ds);
            var sink = new MybatisAuditSink(mapper(ds), Set.of());
            sink.recordOrThrow(record("t1", "EXECUTED",
                    List.of("customers.region"), List.of("华东")));

            CairnAudit row = mapper(ds).selectById("t1");
            assertThat(row).isNotNull();
            assertThat(row.getUserId()).isEqualTo("u1");
            assertThat(row.getOutcome()).isEqualTo("EXECUTED");
            assertThat(row.getMetrics()).isEqualTo("revenue");
            assertThat(row.getGroupBy()).isEqualTo("customers.region");
            assertThat(row.getParams()).isEqualTo("华东");
            assertThat(row.getRowCount()).isNull();
            assertThat(row.getTruncated()).isNull();
        }
    }

    @Nested
    @DisplayName("参数脱敏")
    class Masking {

        @Test
        @DisplayName("敏感字段的值被替换成 ***")
        void sensitiveFieldMasked() {
            var ds = h2();
            TestRepositories.initSchema(ds);
            var sink = new MybatisAuditSink(mapper(ds), Set.of("phone"));
            sink.recordOrThrow(record("t2", "EXECUTED",
                    List.of("customers.phone"), List.of("13812345678")));

            assertThat(mapper(ds).selectById("t2").getParams())
                    .as("手机号不该明文进审计库")
                    .isEqualTo("***");
        }

        @Test
        @DisplayName("非敏感字段保持原值")
        void nonSensitiveKept() {
            var ds = h2();
            TestRepositories.initSchema(ds);
            var sink = new MybatisAuditSink(mapper(ds), Set.of("phone"));
            sink.recordOrThrow(record("t3", "EXECUTED",
                    List.of("customers.region"), List.of("华东")));

            assertThat(mapper(ds).selectById("t3").getParams()).isEqualTo("华东");
        }

        @Test
        @DisplayName("字段名带 dataset 前缀也能识别出敏感列")
        void qualifiedFieldNameMatches() {
            var ds = h2();
            TestRepositories.initSchema(ds);
            var sink = new MybatisAuditSink(mapper(ds), Set.of("phone"));
            // customers.phone 的裸名是 phone，也要命中
            sink.recordOrThrow(record("t4", "EXECUTED",
                    List.of("customers.phone"), List.of("13812345678")));

            assertThat(mapper(ds).selectById("t4").getParams()).isEqualTo("***");
        }

        @Test
        @DisplayName("参数比字段多时保守脱敏 —— 宁可多脱不可漏")
        void extraParamsMaskedConservatively() {
            var ds = h2();
            TestRepositories.initSchema(ds);
            var sink = new MybatisAuditSink(mapper(ds), Set.of());
            // 只给一个字段名，但有两个参数
            sink.recordOrThrow(record("t5", "EXECUTED",
                    List.of("customers.region"), List.of("华东", "华北")));

            assertThat(mapper(ds).selectById("t5").getParams())
                    .as("第二个参数没有对应字段名，无法判断敏感性 → 脱敏")
                    .isEqualTo("华东, ***");
        }
    }

    @Nested
    @DisplayName("失败不阻断")
    class FailureIsolation {

        @Test
        @DisplayName("表不存在时 record 不抛异常，只报警")
        void recordSwallowsError() {
            var ds = h2();
            var sink = new MybatisAuditSink(mapper(ds), Set.of());
            // **故意不建表** —— 写入会失败；不抛异常是这条断言的要点
            sink.record(record("t6", "EXECUTED", List.of(), List.of()));
        }

        @Test
        @DisplayName("建表后 record 也不抛")
        void recordAfterSchema() {
            var ds = h2();
            TestRepositories.initSchema(ds);
            var sink = new MybatisAuditSink(mapper(ds), Set.of());
            sink.record(record("t7", "EXECUTED", List.of(), List.of()));
            assertThat(mapper(ds).selectById("t7")).isNotNull();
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
