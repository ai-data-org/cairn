package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.spec.Cairn;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.ir.TimeGrain;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.plan.CompileResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 发布影响面：用历史查询回放新版本，看哪些从「能查」变成「被拒」。见 ADR-0011。
 *
 * <h2>为什么只编译不执行</h2>
 *
 * <p>影响面关心的是「能不能查」，不是「查出什么」。
 *
 * <p>执行有两个额外问题：真实负载（回放 200 条查询会打到数据库），
 * 以及权限（发布者不一定有所有用户的权限，回放结果会被权限问题污染）。
 *
 * <h2>为什么要先跑旧版本</h2>
 *
 * <p>审计里的每条查询记的是**当时**的结果。如果配置在那之后已经变过，
 * 用旧版本重编会得到与审计不一致的结果 —— 那条查询就不再代表
 * 「现在的行为」，回放它没有意义。
 *
 * <p>所以：先用旧版本重编，与审计记录的 outcome 对不上的就跳过。
 * 这是回放可信的前提。
 */
public final class ImpactAnalysis {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(ImpactAnalysis.class);

    private ImpactAnalysis() {
    }

    /**
     * 一条回放样本。来自审计。
     *
     * @param metrics    指标
     * @param groupBy    维度
     * @param auditOutcome 审计里记的结果（COMPILED / REJECTED），用于校验样本有效性
     */
    public record Sample(
            List<String> metrics,
            List<String> groupBy,
            String auditOutcome,
            /**
             * 这个形状在审计里出现了多少次。
             *
             * <p><b>必须有</b>：审计按形状聚合后，一条样本代表 N 次真实查询。
             * 记成 1 的话影响面会说「1 次查询会失败」，而实际是 3 次 ——
             * 用户看到的规模被缩小了。
             */
            int count
    ) {
        public Sample {
            metrics = metrics == null ? List.of() : List.copyOf(metrics);
            groupBy = groupBy == null ? List.of() : List.copyOf(groupBy);
            count = Math.max(count, 1);
        }

        /** 便捷构造：次数为 1。测试与「单条样本」场景用。 */
        public Sample(List<String> metrics, List<String> groupBy, String auditOutcome) {
            this(metrics, groupBy, auditOutcome, 1);
        }

        /** 查询形状。用于聚合 —— 两条指标维度相同的查询是同一个形状。 */
        public String shape() {
            return String.join(",", metrics) + " | " + String.join(",", groupBy);
        }
    }

    /**
     * 一次回归或修复。
     *
     * @param shape  查询形状
     * @param count  出现次数
     * @param reason 新版本的拒绝原因；修复时为空
     * @param detail 人话说明
     */
    public record Change(String shape, int count, String reason, String detail) {
    }

    /**
     * 影响面报告。
     *
     * @param samples      参与回放的样本数
     * @param skipped      因「旧版本结果与审计不一致」被跳过的条数
     * @param regressions  原本能查、发布后会被拒
     * @param fixes        原本被拒、发布后能查
     * @param unchanged    行为不变
     */
    public record Report(
            int samples,
            int skipped,
            List<Change> regressions,
            List<Change> fixes,
            int unchanged
    ) {
        public Report {
            regressions = regressions == null ? List.of() : List.copyOf(regressions);
            fixes = fixes == null ? List.of() : List.copyOf(fixes);
        }

        /** 有回归就意味着发布会让现有查询开始失败。 */
        public boolean hasRegressions() {
            return !regressions.isEmpty();
        }

        /** 回归涉及的查询次数（不是形状数）。 */
        public int regressionQueries() {
            return regressions.stream().mapToInt(Change::count).sum();
        }

        public int fixQueries() {
            return fixes.stream().mapToInt(Change::count).sum();
        }
    }

    /**
     * 分析。
     *
     * @param oldModel 当前生效的版本。**为空时不跳过任何样本** ——
     *                 没有「旧行为」可对照，只能用审计里的 outcome 当基准
     * @param newModel 待发布的版本
     * @param samples  历史查询
     * @param dialect  编译用方言
     */
    public static Report analyze(SemanticModel oldModel, SemanticModel newModel,
                                 List<Sample> samples, SqlDialect dialect) {
        int skipped = 0;
        int unchanged = 0;
        // 按「形状 + 原因」聚合。同形状同原因只需要看一条。
        Map<String, int[]> regressionCounts = new LinkedHashMap<>();
        Map<String, String[]> regressionDetail = new LinkedHashMap<>();
        Map<String, Integer> fixCounts = new LinkedHashMap<>();

        for (Sample s : samples) {
            if (s.metrics().isEmpty()) {
                continue;
            }
            MetricQuery q = new MetricQuery(s.metrics(), s.groupBy(), List.of(),
                    TimeGrain.DAY, null);

            Verdict oldV = oldModel == null
                    ? verdictOfAudit(s.auditOutcome())
                    : compileVerdict(oldModel, q, dialect);

            // 旧版本的结果要与审计一致，样本才代表「现在的行为」。
            // 不一致说明配置在那之后变过 —— 这条回放没有意义。
            if (oldModel != null && !oldV.consistentWith(s.auditOutcome())) {
                log.warn("样本 {} 被跳过：旧模型重编={}，审计记录={} —— 两者不一致，"
                                + "说明配置在那之后变过",
                        s.shape(), oldV.pass ? "可查" : "被拒", s.auditOutcome());
                skipped++;
                continue;
            }

            Verdict newV = compileVerdict(newModel, q, dialect);
            log.debug("回放 {} → 旧={} 新={}", s.shape(),
                    oldV.pass ? "可查" : "被拒:" + oldV.reason,
                    newV.pass ? "可查" : "被拒:" + newV.reason);

            // 累加的是**次数**而不是「一条样本算一次」——
            // 审计按形状聚合后，一条样本代表 N 次真实查询（ADR-0011）
            if (oldV.pass && newV.pass) {
                unchanged += s.count();
            } else if (oldV.pass && !newV.pass) {
                String key = s.shape() + "\u0000" + newV.reason;
                regressionCounts.computeIfAbsent(key, k -> new int[1])[0] += s.count();
                regressionDetail.putIfAbsent(key,
                        new String[]{newV.reason, newV.message});
            } else if (!oldV.pass && newV.pass) {
                fixCounts.merge(s.shape(), s.count(), Integer::sum);
            } else {
                unchanged += s.count();
            }
        }

        List<Change> regressions = new ArrayList<>();
        for (var e : regressionCounts.entrySet()) {
            String[] parts = e.getKey().split("\u0000", 2);
            String[] detail = regressionDetail.get(e.getKey());
            regressions.add(new Change(parts[0], e.getValue()[0], detail[0], detail[1]));
        }
        // 次数多的排前面 —— 影响最大的先看到
        regressions.sort((a, b) -> Integer.compare(b.count(), a.count()));

        List<Change> fixes = new ArrayList<>();
        fixCounts.forEach((shape, n) -> fixes.add(new Change(shape, n, null, "现在可以查了")));
        fixes.sort((a, b) -> Integer.compare(b.count(), a.count()));

        // 报告里的 samples 是**查询次数**（每条样本带 count），
        // 不是样本条数 —— 用户关心「多少真实查询受影响」
        int totalQueries = samples.stream().mapToInt(Sample::count).sum();
        log.info("影响面回放：{} 条查询（{} 种形状），跳过 {} 条，回归 {} 次，修复 {} 次，不变 {} 条",
                totalQueries, samples.size(), skipped,
                regressions.stream().mapToInt(Change::count).sum(),
                fixCounts.values().stream().mapToInt(Integer::intValue).sum(),
                unchanged);

        return new Report(totalQueries, skipped, regressions, fixes, unchanged);
    }

    /**
     * 编译一次，只看「能不能过」。
     *
     * <p>用**开放策略**：影响面分析的是配置本身，不是某个用户的权限。
     * 用调用方的权限会让结果被权限问题污染 —— 见 ADR-0011。
     */
    private static Verdict compileVerdict(SemanticModel model, MetricQuery q,
                                          SqlDialect dialect) {
        try {
            var r = Cairn.compile(model, q, dialect, Policies.open(), Principal.anonymous());
            if (r instanceof CompileResult.Compiled) {
                return Verdict.ok();
            }
            var rej = (CompileResult.Rejected) r;
            return Verdict.rejected(rej.primaryReason().name(),
                    rej.diagnostics().isEmpty() ? "" : rej.diagnostics().get(0).message());
        } catch (RuntimeException e) {
            return Verdict.rejected("INTERNAL", e.getMessage());
        }
    }

    private static Verdict verdictOfAudit(String outcome) {
        if (outcome == null) {
            return Verdict.ok();
        }
        return switch (outcome.toUpperCase(java.util.Locale.ROOT)) {
            case "COMPILED", "EXECUTED" -> Verdict.ok();
            default -> Verdict.rejected(outcome, "审计记录为 " + outcome);
        };
    }

    /**
     * 编译结论。
     *
     * <p>字段名是 {@code pass} 而不是 {@code ok} ——
     * 后者会与静态工厂 {@code ok()} 冲突（record 的访问器也是 {@code ok()}）。
     */
    private record Verdict(boolean pass, String reason, String message) {
        static Verdict ok() {
            return new Verdict(true, null, null);
        }

        static Verdict rejected(String reason, String message) {
            return new Verdict(false, reason, message);
        }

        /**
         * 与审计记录一致吗。
         *
         * <p>只比「能查 / 被拒」这个二分，不比具体原因 ——
         * 原因可能随着引擎演进而变，但「能不能查」是用户可感知的事实。
         */
        boolean consistentWith(String auditOutcome) {
            if (auditOutcome == null) {
                return true;
            }
            boolean auditOk = switch (auditOutcome.toUpperCase(java.util.Locale.ROOT)) {
                case "COMPILED", "EXECUTED" -> true;
                default -> false;
            };
            return auditOk == pass;
        }
    }
}
