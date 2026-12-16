package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.web.config.AuditQuery;
import com.liusongbo.cairn.web.dto.AuditCountView;
import com.liusongbo.cairn.web.dto.AuditEntryView;
import com.liusongbo.cairn.web.dto.AuditPageResponse;
import com.liusongbo.cairn.web.dto.AuditStatsView;
import org.springframework.stereotype.Service;

import java.sql.SQLException;
import java.util.List;

/** 审计查询。 */
@Service
public class AuditService {

    private final AuditQuery auditQuery;

    public AuditService(AuditQuery auditQuery) {
        this.auditQuery = auditQuery;
    }

    public AuditPageResponse query(Integer daysParam, String user, String outcome,
                                   String keyword, Integer pageParam,
                                   Integer sizeParam) throws SQLException {
        if (!auditQuery.configured()) {
            return AuditPageResponse.unavailable("服务端没有接审计库，查不到历史记录。"
                    + "这不等于「没有人查过」—— 请联系运维开启审计。");
        }
        if (!auditQuery.available()) {
            return AuditPageResponse.unavailable("审计库已连接，但 cairn_audit 表不存在。"
                    + "服务可能刚部署，还没有产生过查询记录。");
        }
        var filter = new AuditQuery.Filter(
                daysParam == null ? 7 : daysParam,
                user, outcome, keyword,
                pageParam == null ? 1 : pageParam,
                sizeParam == null ? 50 : sizeParam);
        var page = auditQuery.query(filter);

        List<AuditEntryView> entries = page.entries().stream()
                .map(e -> new AuditEntryView(
                        e.traceId(),
                        e.at() == null ? null : e.at().toString(),
                        e.userId(),
                        e.roles(),
                        e.outcome(),
                        e.reason(),
                        e.metrics(),
                        e.groupBy(),
                        e.filterFields(),
                        e.grain(),
                        e.rowCount(),
                        e.truncated(),
                        e.elapsedMs(),
                        e.errorMsg(),
                        e.sqlText()))
                .toList();

        var s = page.stats();
        var stats = new AuditStatsView(
                s.byOutcome(),
                counts(s.topReasons()),
                counts(s.topUsers()),
                counts(s.topMetrics()),
                counts(s.topDeniedShapes()));
        return new AuditPageResponse(true, null, filter.days(), page.page(), page.size(),
                page.total(), entries, stats);
    }

    private static List<AuditCountView> counts(List<AuditQuery.Count> cs) {
        return cs.stream().map(c -> new AuditCountView(c.key(), c.count())).toList();
    }
}
