package com.liusongbo.cairn.web.audit;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.liusongbo.cairn.spec.ossie.ModelLint;
import com.liusongbo.cairn.spec.plan.RejectionReason;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 拒绝统计：把一段时间里被拒的查询按原因聚合，直接给出「该改哪里」。
 *
 * <p>与审计页「高频拒绝原因」的区别：这里不只数次数，还带上
 * {@link RejectionReason#fixableBy()}（谁来修）、修复建议，以及
 * 模型体检里能对应的受影响关系名（如缺基数时是哪条 relationship）——
 * 把拒绝变成一份可执行的模型修复清单（路线 L3.3）。
 */
public record RejectionStatsView(
        boolean available,
        @JsonInclude(JsonInclude.Include.NON_NULL) String reason,
        @JsonInclude(JsonInclude.Include.NON_NULL) String period,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer days,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer totalRejections,
        @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Integer> byFixableBy,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<ReasonStat> byReason
) {

    /**
     * 一个拒绝原因的汇总。
     *
     * @param reason                拒绝原因枚举名
     * @param count                 次数
     * @param fixableBy             谁来修：AGENT / MODEL_AUTHOR / ADMIN；未知原因为 null
     * @param recoverable           请求本身能否改好；未知原因为 null
     * @param hint                  给人读的一句话结论（含次数与修复方向）
     * @param suggestion            具体建议（来自 {@link RejectionReason}）
     * @param affectedRelationships 模型体检里同类的受影响关系名（如缺基数的那条 relationship）
     */
    public record ReasonStat(
            String reason,
            int count,
            @JsonInclude(JsonInclude.Include.NON_NULL) String fixableBy,
            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean recoverable,
            String hint,
            @JsonInclude(JsonInclude.Include.NON_NULL) String suggestion,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<String> affectedRelationships
    ) {
    }

    public static RejectionStatsView unavailable(String reason) {
        return new RejectionStatsView(false, reason, null, null, null, null, null);
    }

    /** 纯聚合：不给任何外部依赖，方便单测与 MCP 复用。 */
    public static RejectionStatsView build(int days, List<AuditQuery.RejectionRow> rows,
                                          List<ModelLint.Finding> findings) {
        int d = Math.max(1, Math.min(days, 365));
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (var row : rows) {
            String key = row.reason() == null || row.reason().isBlank()
                    ? "UNKNOWN" : row.reason().trim();
            counts.merge(key, 1, Integer::sum);
        }
        Map<String, Set<String>> relationships = relationshipsByReason(findings);

        List<Map.Entry<String, Integer>> sorted = new ArrayList<>(counts.entrySet());
        sorted.sort(Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue)
                .reversed()
                .thenComparing(Map.Entry::getKey));

        List<ReasonStat> byReason = new ArrayList<>();
        Map<String, Integer> byFixable = new LinkedHashMap<>();
        for (var e : sorted) {
            String reasonName = e.getKey();
            int count = e.getValue();
            RejectionReason rr = parseReason(reasonName);
            String fixableBy = rr == null ? null : rr.fixableBy().name();
            Boolean recoverable = rr == null ? null : rr.isRecoverable();
            String hint = hint(reasonName, count, rr);
            String suggestion = rr == null ? null : rr.suggestionTemplate();
            List<String> rels = relationships.getOrDefault(reasonName, Set.of())
                    .stream().sorted().toList();
            byReason.add(new ReasonStat(reasonName, count, fixableBy, recoverable,
                    hint, suggestion, rels.isEmpty() ? null : rels));
            if (fixableBy != null) {
                byFixable.merge(fixableBy, count, Integer::sum);
            }
        }
        List<Map.Entry<String, Integer>> fixableSorted = new ArrayList<>(byFixable.entrySet());
        fixableSorted.sort(Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue)
                .reversed()
                .thenComparing(Map.Entry::getKey));
        Map<String, Integer> byFixableOrdered = new LinkedHashMap<>();
        for (var e : fixableSorted) {
            byFixableOrdered.put(e.getKey(), e.getValue());
        }
        return new RejectionStatsView(true, null, d + "d", d, rows.size(),
                byFixableOrdered, byReason);
    }

    private static RejectionReason parseReason(String name) {
        try {
            return RejectionReason.valueOf(name);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String hint(String reasonName, int count, RejectionReason rr) {
        if (rr == null) {
            return "有 " + count + " 次查询因为「" + reasonName + "」被拒。";
        }
        String prefix = "有 " + count + " 次查询因为「" + rr.explain() + "」被拒。";
        return switch (rr.fixableBy()) {
            case AGENT -> prefix + "调用方可以自己改："
                    + rr.suggestionTemplate() + "。";
            case MODEL_AUTHOR -> prefix + "这通常是模型配置问题，不是查询问题："
                    + rr.suggestionTemplate() + "。";
            case ADMIN -> prefix + "这是权限或策略配置问题，需要管理员处理："
                    + rr.suggestionTemplate() + "。";
        };
    }

    /**
     * 把模型体检发现按「对应的拒绝原因」归到受影响的关系名。
     *
     * <p>只有能对应到拒绝原因的问题才列出来：例如
     * {@code ModelLint.Code.MISSING_CARDINALITY} → {@code MISSING_CARDINALITY}。
     */
    private static Map<String, Set<String>> relationshipsByReason(List<ModelLint.Finding> findings) {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        if (findings == null) {
            return out;
        }
        for (var f : findings) {
            String reason = switch (f.code()) {
                case MISSING_CARDINALITY -> RejectionReason.MISSING_CARDINALITY.name();
                case HIERARCHY_ANCHOR -> RejectionReason.HIERARCHY_ANCHOR.name();
                case HIERARCHY_ANCHOR_UNVERIFIED -> RejectionReason.HIERARCHY_ANCHOR.name();
                case UNKNOWN_CONCEPT, LEAF_CONCEPT -> null;
            };
            if (reason != null && f.relationship() != null && !f.relationship().isBlank()) {
                out.computeIfAbsent(reason, k -> new LinkedHashSet<>()).add(f.relationship());
            }
        }
        return out;
    }

    /** 转成 MCP / Map 响应形状（省略 null 字段，与 HTTP JSON 保持一致）。 */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", available);
        if (reason != null) {
            out.put("reason", reason);
        }
        if (period != null) {
            out.put("period", period);
        }
        if (days != null) {
            out.put("days", days);
        }
        if (totalRejections != null) {
            out.put("totalRejections", totalRejections);
        }
        if (byFixableBy != null) {
            out.put("byFixableBy", byFixableBy);
        }
        if (byReason != null) {
            List<Map<String, Object>> list = new ArrayList<>();
            for (var r : byReason) {
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("reason", r.reason());
                o.put("count", r.count());
                if (r.fixableBy() != null) {
                    o.put("fixableBy", r.fixableBy());
                }
                if (r.recoverable() != null) {
                    o.put("recoverable", r.recoverable());
                }
                o.put("hint", r.hint());
                if (r.suggestion() != null) {
                    o.put("suggestion", r.suggestion());
                }
                if (r.affectedRelationships() != null) {
                    o.put("affectedRelationships", r.affectedRelationships());
                }
                list.add(o);
            }
            out.put("byReason", list);
        }
        return out;
    }
}
