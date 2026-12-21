package com.liusongbo.cairn.web.audit;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.liusongbo.cairn.web.entity.CairnAudit;
import com.liusongbo.cairn.web.mapper.CairnAuditMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.liusongbo.cairn.web.util.AdminSupport;

/**
 * 审计查询：给运维看的「谁在什么时候查了什么、结果如何」。
 *
 * <p>合库后审计表 {@code cairn_audit} 与配置表在同一个库（ADR-0035）。
 * 查询走 MyBatis-Plus 的 {@link CairnAuditMapper}：按时间窗与条件取回行，
 * 统计（outcome 直方图、Top 原因/用户/指标、被拒形状）在内存里聚合 ——
 * 不写手写 SQL，数据量是「一个时间窗内的审计行」。
 */
public class AuditQuery {

    private final CairnAuditMapper mapper;

    public AuditQuery(CairnAuditMapper mapper) {
        this.mapper = mapper;
    }

    public boolean configured() {
        return mapper != null;
    }

    /** 一条审计记录。**不含 {@code params} 的原始值**。 */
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
    public record Page(List<Entry> entries, int total, int page, int size, Stats stats) {
    }

    /** 聚合统计。 */
    public record Stats(
            Map<String, Integer> byOutcome,
            List<Count> topReasons,
            List<Count> topUsers,
            List<Count> topMetrics,
            List<Count> topDeniedShapes
    ) {
    }

    public record Count(String key, int count) {
    }

    /** 查询条件。全部可选，null / 空表示不限。 */
    public record Filter(int days, String userId, String outcome, String keyword,
                         int page, int size) {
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

    public Page query(Filter f) {
        Instant since = Instant.now().minus(Duration.ofDays(f.days()));
        LambdaQueryWrapper<CairnAudit> q = new LambdaQueryWrapper<CairnAudit>()
                .ge(CairnAudit::getAtTime, since)
                .orderByDesc(CairnAudit::getAtTime);
        if (f.userId() != null) {
            q.eq(CairnAudit::getUserId, f.userId());
        }
        if (f.outcome() != null) {
            q.eq(CairnAudit::getOutcome, f.outcome());
        }
        if (f.keyword() != null) {
            q.and(w -> w.like(CairnAudit::getMetrics, f.keyword())
                    .or().like(CairnAudit::getGroupBy, f.keyword())
                    .or().like(CairnAudit::getUserId, f.keyword()));
        }
        List<CairnAudit> rows = mapper.selectList(q);

        int total = rows.size();
        int from = Math.min((f.page() - 1) * f.size(), total);
        int to = Math.min(from + f.size(), total);
        List<Entry> entries = new ArrayList<>();
        for (CairnAudit r : rows.subList(from, to)) {
            entries.add(map(r));
        }
        Stats stats = stats(rows);
        return new Page(entries, total, f.page(), f.size(), stats);
    }

    /** 一条被拒记录里统计需要的字段。不含参数值与 SQL。 */
    public record RejectionRow(String reason, List<String> metrics) {
    }

    /**
     * 时间窗内的被拒记录（只要 outcome=REJECTED）。
     *
     * <p>供拒绝原因统计使用：只取 reason 与 metrics，不取参数值/SQL/user 原文。
     * 时间窗与 {@link Filter#days()} 同样限制在 1..365 天。
     */
    public List<RejectionRow> rejectionRows(int days) {
        int d = Math.max(1, Math.min(days, 365));
        Instant since = Instant.now().minus(Duration.ofDays(d));
        List<CairnAudit> rows = mapper.selectList(new LambdaQueryWrapper<CairnAudit>()
                .eq(CairnAudit::getOutcome, "REJECTED")
                .ge(CairnAudit::getAtTime, since));
        List<RejectionRow> out = new ArrayList<>();
        for (CairnAudit r : rows) {
            out.add(new RejectionRow(r.getReason(), AdminSupport.splitCsv(r.getMetrics())));
        }
        return out;
    }

    private static Stats stats(List<CairnAudit> rows) {
        return new Stats(
                outcomeHistogram(rows),
                top(rows, "reason", 8),
                top(rows, "user", 8),
                top(rows, "metrics", 8),
                deniedShapes(rows));
    }

    private static Map<String, Integer> outcomeHistogram(List<CairnAudit> rows) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (CairnAudit r : rows) {
            if (r.getOutcome() != null) {
                counts.merge(r.getOutcome(), 1, Integer::sum);
            }
        }
        return sortDesc(counts);
    }

    private static List<Count> top(List<CairnAudit> rows, String column, int n) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (CairnAudit r : rows) {
            String key = switch (column) {
                case "reason" -> r.getReason();
                case "user" -> r.getUserId();
                case "metrics" -> r.getMetrics();
                default -> null;
            };
            if (key != null) {
                counts.merge(key, 1, Integer::sum);
            }
        }
        List<Count> out = new ArrayList<>();
        for (var e : sortDesc(counts).entrySet()) {
            if (out.size() >= n) {
                break;
            }
            out.add(new Count(e.getKey(), e.getValue()));
        }
        return out;
    }

    private static List<Count> deniedShapes(List<CairnAudit> rows) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (CairnAudit r : rows) {
            if (!"REJECTED".equals(r.getOutcome())) {
                continue;
            }
            String shape = (r.getUserId() == null ? "" : r.getUserId())
                    + " · " + (r.getMetrics() == null ? "(无指标)" : r.getMetrics())
                    + " · " + (r.getReason() == null ? "(无原因)" : r.getReason());
            counts.merge(shape, 1, Integer::sum);
        }
        List<Count> out = new ArrayList<>();
        for (var e : sortDesc(counts).entrySet()) {
            if (out.size() >= 10) {
                break;
            }
            out.add(new Count(e.getKey(), e.getValue()));
        }
        return out;
    }

    /** 按次数降序；次数相同保持插入顺序（Java 的稳定排序）。 */
    private static Map<String, Integer> sortDesc(Map<String, Integer> counts) {
        List<Map.Entry<String, Integer>> list = new ArrayList<>(counts.entrySet());
        list.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        Map<String, Integer> out = new LinkedHashMap<>();
        for (var e : list) {
            out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    private static Entry map(CairnAudit r) {
        return new Entry(
                r.getTraceId(),
                r.getAtTime(),
                r.getUserId(),
                AdminSupport.splitCsv(r.getRoles()),
                r.getOutcome(),
                r.getReason(),
                AdminSupport.splitCsv(r.getMetrics()),
                AdminSupport.splitCsv(r.getGroupBy()),
                AdminSupport.splitCsv(r.getFilterFields()),
                r.getGrain(),
                r.getRowCount(),
                r.getTruncated(),
                r.getElapsedMs(),
                r.getErrorMsg(),
                r.getSqlText());
    }


    /**
     * 审计表在不在。
     * 不在时界面要说「审计表不可用」，不能说「没有记录」。
     */
    public boolean available() {
        if (mapper == null) {
            return false;
        }
        try {
            mapper.selectCount(new LambdaQueryWrapper<CairnAudit>());
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }
}
