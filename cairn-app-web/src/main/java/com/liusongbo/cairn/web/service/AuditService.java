package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.web.RequestValidationException;
import com.liusongbo.cairn.web.config.AuditQuery;
import com.liusongbo.cairn.web.config.AuditReadConnection;
import com.liusongbo.cairn.web.support.AdminSupport;
import org.springframework.stereotype.Service;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 审计查询。 */
@Service
public class AuditService {

    private final AuditReadConnection auditConn;

    public AuditService(AuditReadConnection auditConn) {
        this.auditConn = auditConn;
    }

    public Map<String, Object> query(Integer daysParam, String user, String outcome,
                                     String keyword, Integer pageParam,
                                     Integer sizeParam) throws SQLException {
        Map<String, Object> out = new LinkedHashMap<>();
        if (auditConn.connection() == null) {
            out.put("available", false);
            out.put("reason", "服务端没有接审计库，查不到历史记录。"
                    + "这不等于「没有人查过」—— 请联系运维开启审计。");
            return out;
        }
        var aq = new AuditQuery(auditConn.connection());
        if (!aq.available()) {
            out.put("available", false);
            out.put("reason", "审计库已连接，但 cairn_audit 表不存在。"
                    + "服务可能刚部署，还没有产生过查询记录。");
            return out;
        }
        var filter = new AuditQuery.Filter(
                daysParam == null ? 7 : daysParam,
                user, outcome, keyword,
                pageParam == null ? 1 : pageParam,
                sizeParam == null ? 50 : sizeParam);
        var page = aq.query(filter);

        out.put("available", true);
        out.put("days", filter.days());
        out.put("page", page.page());
        out.put("size", page.size());
        out.put("total", page.total());

        List<Map<String, Object>> entries = new ArrayList<>();
        for (var e : page.entries()) {
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("traceId", e.traceId());
            if (e.at() != null) {
                n.put("at", e.at().toString());
            }
            n.put("userId", e.userId());
            n.put("roles", e.roles());
            n.put("outcome", e.outcome());
            AdminSupport.putIfNotNull(n, "reason", e.reason());
            n.put("metrics", e.metrics());
            n.put("groupBy", e.groupBy());
            n.put("filterFields", e.filterFields());
            AdminSupport.putIfNotNull(n, "grain", e.grain());
            AdminSupport.putIfNotNull(n, "rowCount", e.rowCount());
            AdminSupport.putIfNotNull(n, "truncated", e.truncated());
            AdminSupport.putIfNotNull(n, "elapsedMs", e.elapsedMs());
            AdminSupport.putIfNotNull(n, "errorMsg", e.errorMsg());
            AdminSupport.putIfNotNull(n, "sql", e.sqlText());
            entries.add(n);
        }
        out.put("entries", entries);

        Map<String, Object> st = new LinkedHashMap<>();
        Map<String, Object> byOutcome = new LinkedHashMap<>();
        page.stats().byOutcome().forEach(byOutcome::put);
        st.put("byOutcome", byOutcome);
        st.put("topReasons", counts(page.stats().topReasons()));
        st.put("topUsers", counts(page.stats().topUsers()));
        st.put("topMetrics", counts(page.stats().topMetrics()));
        st.put("topDeniedShapes", counts(page.stats().topDeniedShapes()));
        out.put("stats", st);
        return out;
    }

    private static List<Map<String, Object>> counts(List<AuditQuery.Count> cs) {
        List<Map<String, Object>> arr = new ArrayList<>();
        for (var c : cs) {
            arr.add(AdminSupport.map("key", c.key(), "count", c.count()));
        }
        return arr;
    }
}
