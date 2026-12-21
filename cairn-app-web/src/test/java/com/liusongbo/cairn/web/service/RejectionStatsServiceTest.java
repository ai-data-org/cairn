package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.spec.ossie.ModelLint;
import com.liusongbo.cairn.web.audit.AuditQuery;
import com.liusongbo.cairn.web.audit.RejectionStatsView;
import com.liusongbo.cairn.web.config.TestDataSources;
import com.liusongbo.cairn.web.config.TestDb;
import com.liusongbo.cairn.web.entity.CairnAudit;
import com.liusongbo.cairn.web.mapper.CairnAuditMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("拒绝统计")
class RejectionStatsServiceTest {

    private DataSource ds;

    @BeforeEach
    void setUp() {
        ds = TestDataSources.h2("rejstats");
        TestDb.initSchema(ds);
    }

    private void audit(String trace, String reason, String metrics, String outcome) {
        var row = new CairnAudit();
        row.setTraceId(trace);
        row.setAtTime(Instant.now());
        row.setUserId("u1");
        row.setOutcome(outcome);
        row.setReason(reason);
        row.setMetrics(metrics);
        TestDb.mapper(ds, CairnAuditMapper.class).insert(row);
    }

    @Test
    @DisplayName("按原因聚合，带 fixableBy / 建议 / 次数排序")
    void aggregatesByReason() {
        audit("t1", "MISSING_CARDINALITY", "revenue", "REJECTED");
        audit("t2", "MISSING_CARDINALITY", "revenue", "REJECTED");
        audit("t3", "FORBIDDEN", "revenue", "REJECTED");
        audit("t4", null, "revenue", "EXECUTED");

        var query = new AuditQuery(TestDb.mapper(ds, CairnAuditMapper.class));
        var view = new RejectionStatsService(query, null).stats(7);

        assertThat(view.available()).isTrue();
        assertThat(view.totalRejections()).isEqualTo(3);
        assertThat(view.byFixableBy()).containsEntry("MODEL_AUTHOR", 2)
                .containsEntry("ADMIN", 1);
        assertThat(view.byReason()).hasSize(2);
        assertThat(view.byReason().get(0).reason()).isEqualTo("MISSING_CARDINALITY");
        assertThat(view.byReason().get(0).count()).isEqualTo(2);
        assertThat(view.byReason().get(0).fixableBy()).isEqualTo("MODEL_AUTHOR");
        assertThat(view.byReason().get(0).hint()).contains("2 次");
        assertThat(view.byReason().get(0).suggestion()).isNotBlank();
        assertThat(view.byReason().get(1).reason()).isEqualTo("FORBIDDEN");
    }

    @Test
    @DisplayName("模型体检发现能归到对应拒绝原因与受影响关系")
    void attachesAffectedRelationships() {
        audit("t1", "MISSING_CARDINALITY", "revenue", "REJECTED");
        var stats = RejectionStatsView.build(7,
                List.of(new AuditQuery.RejectionRow("MISSING_CARDINALITY", List.of("revenue"))),
                List.of(new ModelLint.Finding(ModelLint.Code.MISSING_CARDINALITY,
                        ModelLint.Severity.BLOCKING, "items_to_orders", "缺基数", "补上")));
        assertThat(stats.byReason().get(0).affectedRelationships())
                .containsExactly("items_to_orders");
    }

    @Test
    @DisplayName("未知拒绝原因不伪造 fixableBy，只给次数与提示")
    void unknownReasonIsHonest() {
        audit("t1", "SOMETHING_NEW", "revenue", "REJECTED");
        var query = new AuditQuery(TestDb.mapper(ds, CairnAuditMapper.class));
        var view = new RejectionStatsService(query, null).stats(7);
        assertThat(view.byReason().get(0).reason()).isEqualTo("SOMETHING_NEW");
        assertThat(view.byReason().get(0).fixableBy()).isNull();
        assertThat(view.byReason().get(0).hint()).contains("SOMETHING_NEW");
        assertThat(view.byFixableBy()).isEmpty();
    }

    @Test
    @DisplayName("时间窗外的记录不计入")
    void windowFiltersOldRows() {
        var old = new CairnAudit();
        old.setTraceId("old");
        old.setAtTime(Instant.now().minusSeconds(10 * 24 * 3600L));
        old.setUserId("u1");
        old.setOutcome("REJECTED");
        old.setReason("FORBIDDEN");
        old.setMetrics("revenue");
        TestDb.mapper(ds, CairnAuditMapper.class).insert(old);
        audit("t1", "FORBIDDEN", "revenue", "REJECTED");

        var query = new AuditQuery(TestDb.mapper(ds, CairnAuditMapper.class));
        assertThat(new RejectionStatsService(query, null).stats(7).totalRejections()).isEqualTo(1);
        assertThat(new RejectionStatsService(query, null).stats(30).totalRejections()).isEqualTo(2);
    }

    @Test
    @DisplayName("没有审计表时返回 available=false 的说明，不假装「没有拒绝」")
    void unavailableWhenNoTable() {
        var ds2 = TestDataSources.h2("rejstats_none");
        var query = new AuditQuery(TestDb.mapper(ds2, CairnAuditMapper.class));
        var view = new RejectionStatsService(query, null).stats(7);
        assertThat(view.available()).isFalse();
        assertThat(view.reason()).isNotBlank();
    }
}
