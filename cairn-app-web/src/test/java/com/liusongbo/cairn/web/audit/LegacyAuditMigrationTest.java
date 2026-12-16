package com.liusongbo.cairn.web.audit;

import com.liusongbo.cairn.web.config.SchemaInitializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("旧审计库数据迁移")
class LegacyAuditMigrationTest {

    @Test
    @DisplayName("按 trace_id 幂等复制，不删除源数据")
    void idempotentCopy() throws Exception {
        String suffix = ";DB_CLOSE_DELAY=-1;MODE=MySQL";
        var srcDs = new org.h2.jdbcx.JdbcDataSource();
        srcDs.setURL("jdbc:h2:mem:legacySrc" + System.nanoTime() + suffix);
        srcDs.setUser("sa");
        var dstDs = new org.h2.jdbcx.JdbcDataSource();
        dstDs.setURL("jdbc:h2:mem:legacyDst" + System.nanoTime() + suffix);
        dstDs.setUser("sa");

        SchemaInitializer.ensureSchema(dstDs);

        // 源库建旧审计表并放 2 条
        String ddl;
        try (var in = LegacyAuditMigrationTest.class.getResourceAsStream("/cairn-schema.sql")) {
            ddl = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        int idx = ddl.indexOf("CREATE TABLE IF NOT EXISTS cairn_audit");
        String create = ddl.substring(idx, ddl.indexOf(";", idx));
        try (Connection c = srcDs.getConnection(); Statement st = c.createStatement()) {
            st.execute(create);
            st.execute("""
                    INSERT INTO cairn_audit (trace_id, at_time, user_id, outcome, metrics,
                                             elapsed_ms)
                    VALUES ('t1', CURRENT_TIMESTAMP, 'u1', 'EXECUTED', 'revenue', 5),
                           ('t2', CURRENT_TIMESTAMP, 'u2', 'REJECTED', 'revenue', 2)
                    """);
        }
        try (Connection c = dstDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("""
                    INSERT INTO cairn_audit (trace_id, at_time, user_id, outcome, metrics,
                                             elapsed_ms)
                    VALUES ('t1', CURRENT_TIMESTAMP, 'u1', 'EXECUTED', 'revenue', 5)
                    """);
        }

        var r1 = LegacyAuditMigration.migrate(dstDs,
                srcDs.getURL(), "sa", "");
        assertThat(r1.scanned()).isEqualTo(2);
        assertThat(r1.inserted()).isEqualTo(1);
        assertThat(r1.skipped()).isEqualTo(1);

        // 再跑一次全部跳过
        var r2 = LegacyAuditMigration.migrate(dstDs,
                srcDs.getURL(), "sa", "");
        assertThat(r2.inserted()).isZero();
        assertThat(r2.skipped()).isEqualTo(2);

        // 源数据仍在
        try (Connection c = srcDs.getConnection(); Statement st = c.createStatement();
             var rs = st.executeQuery("SELECT COUNT(*) FROM cairn_audit")) {
            rs.next();
            assertThat(rs.getInt(1)).isEqualTo(2);
        }
        try (Connection c = dstDs.getConnection(); Statement st = c.createStatement();
             var rs = st.executeQuery("SELECT COUNT(*) FROM cairn_audit")) {
            rs.next();
            assertThat(rs.getInt(1)).isEqualTo(2);
        }
    }
}
