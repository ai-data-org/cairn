package com.cairn.spec;

import com.cairn.spec.auth.AccessPolicy;
import com.cairn.spec.auth.Principal;
import com.cairn.spec.auth.RowScope;
import com.cairn.spec.emit.RenderedSql;
import com.cairn.spec.emit.SqlDialect;
import com.cairn.spec.emit.SqlRenderer;
import com.cairn.spec.ir.Filter;
import com.cairn.spec.ir.MetricQuery;
import com.cairn.spec.model.Dataset;
import com.cairn.spec.model.Metric;
import com.cairn.spec.model.SemanticModel;
import com.cairn.spec.plan.CompileResult;
import com.cairn.spec.plan.Plan;
import com.cairn.spec.plan.PlanningResult;
import com.cairn.spec.plan.Planner;
import com.cairn.spec.plan.RejectionReason;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 编译入口：把「谁在问什么」变成「一段可执行的 SQL 或者一个拒绝」。
 *
 * <h2>顺序是设计的一部分</h2>
 *
 * <ol>
 *   <li><b>先权限，后解析。</b>先判断能不能用这些指标，再判断它们存不存在。
 *       反过来的话，响应差异会泄露「系统里有哪些指标」——
 *       「不存在」与「没权限」的响应必须不可区分（ADR-0007）</li>
 *   <li><b>再规划。</b>基数判定、fan trap 拒绝都在这一步</li>
 *   <li><b>最后渲染。</b>行级谓词与脱敏在这里拼进 SQL</li>
 * </ol>
 *
 * <h2>权限在渲染阶段生效，但决定在编译早期做出</h2>
 *
 * <p>行级过滤要拼进 WHERE，那是渲染器干的活。但「允许 / 拒绝」的判断
 * 必须在最前面 —— 否则一个没有权限的查询会先走完规划与渲染，
 * 中间产生的 SQL 可能进日志、进异常信息。
 *
 * <p>所以这里在入口处算好 {@link AccessContext}，往下传。
 */
public final class Cairn {

    private Cairn() {
    }

    /**
     * 编译。
     *
     * @param model   语义模型
     * @param query   查询
     * @param dialect 目标方言
     * @param policy  权限策略。传 {@link com.cairn.spec.auth.Policies#denyAll()} 表示全拒
     * @param who     谁在查
     */
    public static CompileResult compile(SemanticModel model, MetricQuery query,
                                        SqlDialect dialect, AccessPolicy policy, Principal who) {
        return compile(model, query, dialect, policy, who,
                com.cairn.spec.ir.ConceptClosure.none());
    }

    /**
     * 编译，带概念闭包（本体层）。
     *
     * <p>{@code closure} 决定「按父概念筛选」是否自动展开成子概念。
     * 传 {@link com.cairn.spec.ir.ConceptClosure#none()} 表示不展开 ——
     * 与上一个重载等价。
     *
     * <p>展开发生在**权限检查之后、规划之前**：先确认「他能用这个字段」
     * （对象级），再展开成 {@code IN (...)} —— 顺序反过来的话，
     * 展开出来的子概念可能包含他没权限的值。
     */
    public static CompileResult compile(SemanticModel model, MetricQuery query,
                                        SqlDialect dialect, AccessPolicy policy, Principal who,
                                        com.cairn.spec.ir.ConceptClosure closure) {
        // ① 权限。先于解析 —— 见类注释。
        AccessContext access = checkAccess(model, query, policy, who);
        if (access.denied()) {
            return new CompileResult.Rejected(access.denials(), List.of());
        }

        // ② 按本体闭包展开筛选，再合并行级过滤。
        //
        // 展开放在权限检查之后：先确认「他能用这个字段」（对象级），
        // 再展开成子概念 —— 顺序反过来的话，展开出来的子概念
        // 可能包含他没权限的值。
        List<Filter> expanded = com.cairn.spec.ir.OntologyExpansion.expand(
                model, closure, query.filters());
        MetricQuery withClosure = expanded == query.filters()
                ? query
                : new MetricQuery(query.metrics(), query.groupBy(), expanded,
                        query.grain(), query.limit());

        // 行级过滤与查询条件合并。策略条件是 AND 关系，调用方无法绕过。
        MetricQuery guarded = withRowFilters(withClosure, access);

        // ③ 规划 + 渲染。
        PlanningResult planned = Planner.plan(model, guarded);
        if (!(planned instanceof PlanningResult.Planned p)) {
            var failure = (PlanningResult.Failure) planned;
            return new CompileResult.Rejected(failure.diagnostics(), failure.alternatives());
        }

        RenderedSql sql;
        try {
            sql = SqlRenderer.render(model, guarded, p.plan(), dialect, access);
        } catch (SqlRenderer.MaskedDimensionException e) {
            // 脱敏列被用作维度。这不是渲染错误，是权限与查询的冲突 ——
            // 必须在编译期拒绝，而不是渲染出会塌成一行、泄露行数的 SQL。
            return new CompileResult.Rejected(List.of(new CompileResult.Diagnostic(
                    RejectionReason.MASKED_DIMENSION,
                    CompileResult.Diagnostic.Severity.ERROR,
                    "字段「" + e.field() + "」对你已脱敏，不能用作分组维度 —— "
                            + "把它渲染成 NULL 后再分组会让所有行塌成一组，"
                            + "等于泄露总行数",
                    List.of(e.field()))), List.of());
        }
        return new CompileResult.Compiled(
                sql.sql(), sql.params(), p.plan(), toQueryPlan(p.plan()), p.warnings());
    }

    /** 没有权限时的便捷入口：直接全拒。 */
    public static CompileResult compile(SemanticModel model, MetricQuery query, SqlDialect dialect) {
        return compile(model, query, dialect,
                com.cairn.spec.auth.Policies.denyAll(), Principal.anonymous());
    }

    // ────────────────────────────────────────────────────────
    // 权限检查
    // ────────────────────────────────────────────────────────

    /**
     * 权限判定的结果，往下传给渲染器。
     *
     * @param rowScopes    dataset → 行级作用域
     * @param maskedFields dataset → 需要脱敏的列
     * @param denials      拒绝时的诊断（非空即拒）
     */
    public record AccessContext(
            java.util.Map<String, RowScope> rowScopes,
            java.util.Map<String, Set<String>> maskedFields,
            List<CompileResult.Diagnostic> denials
    ) {
        public AccessContext {
            rowScopes = rowScopes == null ? java.util.Map.of() : java.util.Map.copyOf(rowScopes);
            maskedFields = maskedFields == null ? java.util.Map.of() : java.util.Map.copyOf(maskedFields);
            denials = denials == null ? List.of() : List.copyOf(denials);
        }

        public boolean denied() {
            return !denials.isEmpty();
        }

        public RowScope scopeOf(String dataset) {
            // 没有显式作用域 → 拒绝。默认值是 Denied（ADR-0007）。
            return rowScopes.getOrDefault(dataset, new RowScope.Denied());
        }

        public boolean isMasked(String dataset, String field) {
            return maskedFields.getOrDefault(dataset, Set.of()).contains(field);
        }

        /** 无限制上下文。内部使用，跳过权限检查时用。 */
        public static AccessContext unrestricted() {
            return new AccessContext(java.util.Map.of(), java.util.Map.of(), List.of());
        }
    }

    private static AccessContext checkAccess(SemanticModel model, MetricQuery query,
                                             AccessPolicy policy, Principal who) {
        List<CompileResult.Diagnostic> denials = new ArrayList<>();
        java.util.Map<String, RowScope> scopes = new java.util.LinkedHashMap<>();
        java.util.Map<String, Set<String>> masked = new java.util.LinkedHashMap<>();

        // 指标级：逐个判断。**不管它存不存在** —— 存在性判断放到后面，
        // 否则「不存在」与「没权限」的响应会不一样。
        for (String name : query.metrics()) {
            Metric m = model.metric(name).orElse(null);
            if (m == null) {
                // 不存在 —— 这里也返回「无权或不存在」，与没权限不可区分
                denials.add(forbiddenOrUnknown(name, "指标"));
                continue;
            }
            if (!policy.canUseMetric(who, model, m).allows()) {
                denials.add(forbiddenOrUnknown(name, "指标"));
                continue;
            }
            // 指标所属的 dataset 也要有权限
            String owner = m.owner();
            if (owner != null) {
                Dataset d = model.dataset(owner).orElse(null);
                if (d == null || !policy.canUseDataset(who, model, d).allows()) {
                    denials.add(forbiddenOrUnknown(owner, "数据表"));
                }
            }
        }

        // 维度级：先查存在性，再查权限。
        // 维度与指标不同 —— 调用方本来就要知道模型有哪些字段才能提问，
        // 所以这里的存在性判断不构成额外泄露。
        for (String ref : query.groupBy()) {
            var lookup = model.lookupField(ref);
            if (lookup instanceof SemanticModel.FieldLookup.Found f) {
                Dataset d = model.dataset(f.dataset()).orElse(null);
                if (d != null && !policy.canUseDataset(who, model, d).allows()) {
                    denials.add(forbiddenOrUnknown(ref, "字段"));
                }
            }
        }

        if (!denials.isEmpty()) {
            return new AccessContext(scopes, masked, denials);
        }

        // 行级与列级：对查询会触及的每张表都算一次。
        // 这里用模型的全部 dataset，而不是「查询涉及的」——
        // 因为规划阶段才知道涉及哪些，而权限必须在规划之前定。
        // 代价是对未用到的表也调了策略，收益是顺序简单、不会漏。
        Set<String> touched = new LinkedHashSet<>(model.datasets().keySet());
        for (String ds : touched) {
            Dataset d = model.datasets().get(ds);
            if (d == null) {
                continue;
            }
            RowScope scope = policy.rowScope(who, model, d);
            scopes.put(ds, scope);
            Set<String> m = policy.maskedFields(who, model, d);
            if (m != null && !m.isEmpty()) {
                masked.put(ds, Set.copyOf(m));
            }
        }

        return new AccessContext(scopes, masked, List.of());
    }

    /**
     * 「无权访问或不存在」。
     *
     * <p><b>措辞刻意模糊。</b>如果没权限时说「无权」，不存在时说「不存在」，
     * 攻击者就能用响应差异枚举出系统里有哪些指标。
     *
     * <p>也不附「相近的名字」—— 那是一种泄露。
     */
    private static CompileResult.Diagnostic forbiddenOrUnknown(String name, String kind) {
        return new CompileResult.Diagnostic(
                RejectionReason.FORBIDDEN,
                CompileResult.Diagnostic.Severity.ERROR,
                kind + "「" + name + "」不可用：无权访问或不存在",
                List.of());
    }

    // ────────────────────────────────────────────────────────
    // 行级过滤合并
    // ────────────────────────────────────────────────────────

    /**
     * 把策略的行级条件 AND 进查询。
     *
     * <p><b>不能替换调用方的条件</b> —— 那会让调用方「用自己的筛选绕过策略」
     * 变成可能。只能是 AND。
     */
    private static MetricQuery withRowFilters(MetricQuery query, AccessContext access) {
        List<Filter> merged = new ArrayList<>(query.filters());
        for (var e : access.rowScopes().entrySet()) {
            if (e.getValue() instanceof RowScope.Restricted r) {
                merged.addAll(r.filters());
            }
        }
        return new MetricQuery(query.metrics(), query.groupBy(), merged,
                query.grain(), query.limit());
    }

    private static com.cairn.spec.plan.QueryPlan toQueryPlan(Plan plan) {
        List<com.cairn.spec.plan.QueryPlan.DatasetAccess> accesses = new ArrayList<>();
        for (Plan.AggregationUnit u : plan.units()) {
            if (u.factDataset() != null) {
                accesses.add(new com.cairn.spec.plan.QueryPlan.DatasetAccess(
                        u.factDataset(), u.factDataset(),
                        com.cairn.spec.plan.QueryPlan.DatasetAccess.Role.MEASURE_SOURCE));
            }
        }
        List<com.cairn.spec.plan.QueryPlan.JoinStep> joins = plan.joins().stream()
                .map(j -> new com.cairn.spec.plan.QueryPlan.JoinStep(
                        j.from(), j.to(), j.relationship(), j.cardinality()))
                .toList();
        return new com.cairn.spec.plan.QueryPlan(
                accesses, joins, plan.aggregateLocality(), plan.grain());
    }
}
