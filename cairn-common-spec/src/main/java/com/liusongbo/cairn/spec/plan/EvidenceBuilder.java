package com.liusongbo.cairn.spec.plan;

import com.liusongbo.cairn.spec.auth.RowScope;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.model.Metric;
import com.liusongbo.cairn.spec.model.SemanticModel;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 从一次**已经成功**的编译里，把「它凭什么对」抽出来。
 *
 * <h2>为什么放在编译之后而不是重新算一遍</h2>
 *
 * <p>证据必须是**那次编译真的用过的判定**。如果这里重新跑一套逻辑，
 * 它可能和编译器得出不同结论 —— 那时证据就在说谎，而且说得很有道理。
 * 所以输入只有编译的产物（计划、权限上下文、诊断），不重新规划。
 *
 * <h2>每条 check 对应哪个真实分支</h2>
 *
 * <ul>
 *   <li>{@code join_safe}：{@link QueryPlan.JoinStep#cardinality()} 全部不放大。
 *       这条只覆盖**事实表到维度**这一段 —— 分治聚合下聚合发生在 CTE 内部，
 *       维度侧放大不复制 measure</li>
 *   <li>{@code no_unknown_cardinality}：计划里没有 UNKNOWN 的边。
 *       有 UNKNOWN 时规划本就可能被拒；能走到这里说明检查过了</li>
 *   <li>{@code additive}：指标声明了可加。分治聚合的正确性依赖它</li>
 *   <li>{@code aggregate_locality}：多事实表时走了分治聚合</li>
 *   <li>{@code no_warnings}：编译没有留下警告。粒度被自动提升之类的事要能看见</li>
 * </ul>
 *
 * <p>**不写「已校验无放大」这种话**：{@code join_safe} 的依据是逐条边列出来的
 * 基数，边改了它就会变。
 */
public final class EvidenceBuilder {

    private EvidenceBuilder() {
    }

    /**
     * 组装证据包。
     *
     * @param model   模型。用来查指标的可加性与 dataset
     * @param query   这次查询。用来知道要证明哪些指标
     * @param plan    编译产出的计划
     * @param access  这次编译用的权限上下文 —— 行级收窄要从这里读，不能另算
     * @param notes   编译留下的诊断（警告 / 信息）
     */
    public static Evidence build(SemanticModel model, MetricQuery query,
                                 QueryPlan plan, Object access, List<Plan.AggregationUnit> units,
                                 List<CompileResult.Diagnostic> notes) {
        List<String> metrics = query.metrics();
        Set<String> facts = new LinkedHashSet<>();
        for (Plan.AggregationUnit u : units) {
            if (u.factDataset() != null) {
                facts.add(u.factDataset());
            }
        }

        var path = new Evidence.Path(metrics, List.copyOf(facts), plan.joins());

        List<Evidence.Check> checks = new ArrayList<>();

        checks.add(joinSafe(plan));
        checks.add(noUnknownCardinality(plan));
        checks.add(additive(model, metrics));
        checks.add(locality(plan, units.size()));
        checks.add(warnings(notes));

        // 行级收窄要看**所有读到的表**，不只是事实表。
        // 实测踩过：策略把条件加在维度表 customers 上，而当时只遍历事实表，
        // 于是证据说「未收窄」—— 用户会以为拿到的是全量。
        Set<String> readDatasets = new LinkedHashSet<>(facts);
        for (var d : plan.datasets()) {
            readDatasets.add(d.dataset());
        }
        return new Evidence(path, checks,
                rowScopes(access, readDatasets, model),
                new Evidence.Aggregation(plan.aggregateLocality(), plan.grain(), units.size()),
                hierarchies(model, query));
    }

    /** 逐条列出走过的边的基数 —— 依据是值，不是结论。 */
    private static Evidence.Check joinSafe(QueryPlan plan) {
        if (plan.joins().isEmpty()) {
            // 单表查询没有任何 join。这**不是**「证明安全了」，是「不需要证明」。
            // 措辞要准确：joins 只覆盖事实表到维度那一段，层级展开、
            // 闭包表子查询都不在 plan.joins() 里 —— 说「没有跨表 join」
            // 会让用户以为只有一张表被读（实测踩过）。
            return new Evidence.Check("join_safe", true,
                    "查询计划里没有事实表到维度的 join 边，这一层不存在行放大",
                    Evidence.Check.Kind.CORRECTNESS);
        }
        List<String> expanding = new ArrayList<>();
        List<String> lines = new ArrayList<>();
        for (var j : plan.joins()) {
            String card = j.cardinality() == null ? "UNKNOWN" : j.cardinality();
            lines.add(j.from() + " → " + j.to() + "（" + card + "）");
            if ("ONE_TO_MANY".equalsIgnoreCase(card)) {
                expanding.add(j.from() + " → " + j.to());
            }
        }
        if (expanding.isEmpty()) {
            return new Evidence.Check("join_safe", true,
                    "走过的 " + plan.joins().size() + " 条边都不放大行数：" + String.join("、", lines),
                    Evidence.Check.Kind.CORRECTNESS);
        }
        // 分治聚合下维度侧放大不复制 measure —— 但如果聚合不在 CTE 内部，
        // 这里就该是 false。当前实现只在该前提下才放行，所以到这一步意味着
        // 没有启用分治聚合却有放大边，那值得如实标出来
        return new Evidence.Check("join_safe", false,
                "这些边会放大行数：" + String.join("、", expanding)
                        + "。若未启用分治聚合，聚合结果会被重复计数",
                Evidence.Check.Kind.CORRECTNESS);
    }

    private static Evidence.Check noUnknownCardinality(QueryPlan plan) {
        List<String> unknown = new ArrayList<>();
        for (var j : plan.joins()) {
            if (j.cardinality() == null || "UNKNOWN".equalsIgnoreCase(j.cardinality())) {
                unknown.add(j.from() + " → " + j.to());
            }
        }
        if (unknown.isEmpty()) {
            return new Evidence.Check("no_unknown_cardinality", true,
                    "所有 join 边都声明了基数", Evidence.Check.Kind.CORRECTNESS);
        }
        return new Evidence.Check("no_unknown_cardinality", false,
                "这些边没有声明基数，无法判断会不会放大：" + String.join("、", unknown)
                        + "。查询能跑，但正确性没有被证明",
                Evidence.Check.Kind.CORRECTNESS);
    }

    /**
     * 可加性是分治聚合的前提，而分治聚合是多事实表数字正确的前提。
     *
     * <p>判定要与编译器一致：{@code QueryBinder} 用的是
     * 「声明可加 **且** 表达式里没有不可加函数」。早先这里只看声明，
     * 于是 {@code COUNT(DISTINCT ...)} 这类表达式会让证据说「可加」，
     * 而规划器在同一次编译里已经把它当成不可加了 —— 两处结论打架时，
     * 用户该信哪一个？
     *
     * <p>所以两个来源分别说清：声明的、表达式里认出来的。
     */
    private static Evidence.Check additive(SemanticModel model, List<String> metricNames) {
        List<String> declared = new ArrayList<>();
        List<String> inferred = new ArrayList<>();
        for (String name : metricNames) {
            Metric m = model.metric(name).orElse(null);
            if (m == null) {
                continue;
            }
            if (!m.additive()) {
                declared.add(name);
            } else if (com.liusongbo.cairn.spec.model.ExpressionInspector
                    .isNonAdditive(model.datasets(), model.metrics(), name)) {
                // 声明为可加，但表达式里有 COUNT(DISTINCT) / MEDIAN 之类
                inferred.add(name);
            }
        }
        if (declared.isEmpty() && inferred.isEmpty()) {
            return new Evidence.Check("additive", true,
                    "参与查询的指标都声明了可加，表达式里也没有不可加函数 —— "
                            + "可以先在各表粒度聚合再合并",
                    Evidence.Check.Kind.CORRECTNESS);
        }
        List<String> parts = new ArrayList<>();
        if (!declared.isEmpty()) {
            parts.add("声明为不可加：" + String.join("、", declared));
        }
        if (!inferred.isEmpty()) {
            parts.add("声明了可加，但表达式里有不可加函数（如 COUNT DISTINCT / MEDIAN）："
                    + String.join("、", inferred));
        }
        // 措辞要准确：不可加指标**不是**「单表查询就没事」。
        //
        // 实测：COUNT(DISTINCT transaction_no) 按品类分组，各组相加
        // 会比真实票数高 66% —— 同一张小票里既有鲜食又有饮品时，
        // 两个类别各计了一次。这仍然是单表查询，Cairn 不会拒绝它。
        //
        // 所以能说的是：跨粒度合并会被拒绝；分组后求和在数学上不成立，
        // 但那属于调用方要自己判断的语义，引擎不代他拒绝。
        return new Evidence.Check("additive", false,
                String.join("；", parts)
                        + "。它们不能跨粒度先聚合再合并（多事实表时会被拒绝："
                        + "NON_ADDITIVE_MEASURE）；单表内按维度分组则会执行，"
                        + "但那时的值不能跨组相加或求平均 —— 比率类指标（毛利率、"
                        + "退款率）相加没有意义，去重计数类（交易单数）相加会重复"
                        + "计同一张小票。要看合计，请去掉分组重新查",
                Evidence.Check.Kind.CORRECTNESS);
    }

    private static Evidence.Check locality(QueryPlan plan, int unitCount) {
        if (unitCount <= 1) {
            return new Evidence.Check("aggregate_locality", true,
                    "只有一个聚合单元，不存在多事实表合并", Evidence.Check.Kind.CORRECTNESS);
        }
        if (plan.aggregateLocality()) {
            return new Evidence.Check("aggregate_locality", true,
                    unitCount + " 张事实表各自在自己的粒度上聚合后再合并 —— "
                            + "不会出现「先 join 再聚合」导致的重复计数",
                    Evidence.Check.Kind.CORRECTNESS);
        }
        return new Evidence.Check("aggregate_locality", false,
                "有 " + unitCount + " 个聚合单元但没有走分治聚合 —— "
                        + "多事实表的合并方式需要核对",
                Evidence.Check.Kind.CORRECTNESS);
    }

    private static Evidence.Check warnings(List<CompileResult.Diagnostic> notes) {
        if (notes == null || notes.isEmpty()) {
            return new Evidence.Check("no_warnings", true,
                    "编译没有留下警告", Evidence.Check.Kind.CORRECTNESS);
        }
        List<String> msgs = new ArrayList<>();
        for (var d : notes) {
            msgs.add(d.reason() + "：" + d.message());
        }
        return new Evidence.Check("no_warnings", false,
                "编译有 " + notes.size() + " 条提示：" + String.join("；", msgs),
                Evidence.Check.Kind.CORRECTNESS);
    }

    /**
     * 行级收窄。
     *
     * <p>从**这次编译用的**权限上下文里读，不重新问策略 —— 重新问可能得到
     * 不同答案（策略变过），那时证据描述的不是这次查询。
     */
    private static List<Evidence.RowScopeNote> rowScopes(Object accessObj, Set<String> datasets,
                                                          SemanticModel model) {
        List<Evidence.RowScopeNote> out = new ArrayList<>();
        if (!(accessObj instanceof com.liusongbo.cairn.spec.Cairn.AccessContext access)) {
            return out;
        }
        for (String ds : datasets) {
            RowScope scope = access.rowScopes().get(ds);
            if (scope == null) {
                // 没显式给作用域 —— 默认 Denied，但能走到这里说明查询被拒了。
                // 这里如实记「没记录」，不猜
                out.add(new Evidence.RowScopeNote(ds, List.of(), false));
                continue;
            }
            if (scope instanceof RowScope.Restricted r) {
                List<String> descs = new ArrayList<>();
                for (var f : r.filters()) {
                    descs.add(describe(f));
                }
                out.add(new Evidence.RowScopeNote(ds, descs, true));
            } else if (scope instanceof RowScope.Unrestricted) {
                out.add(new Evidence.RowScopeNote(ds, List.of(), false));
            }
        }
        return out;
    }

    /**
     * 层级展开读了哪几张表。
     *
     * <p>从查询的筛选条件里读 —— 层级筛选一定会去读树（递归 CTE 或闭包表），
     * 而 plan.datasets() 里没有它。不披露的话，用户看到「只读了 costs」
     * 就不会想到还有一棵树在背后被查（ADR-0030 实测：坏闭包表让数字悄悄变小）。
     */
    private static List<Evidence.HierarchyExpansion> hierarchies(SemanticModel model,
                                                                 MetricQuery query) {
        List<Evidence.HierarchyExpansion> out = new ArrayList<>();
        for (var f : query.filters()) {
            if (!(f.value() instanceof com.liusongbo.cairn.spec.ir.Filter.Value.Hierarchy h)) {
                continue;
            }
            var rel = model.hierarchyOf(h.concept());
            if (rel == null) {
                continue;
            }
            boolean closure = rel.hasClosure();
            // 读的是**物理表**，不是 dataset 名。递归时那张树就是节点表的 source，
            // 只说「depts」会让人以为它在讲 dataset（实测踩过：用户会去核对
            // 一张叫 depts 的表，而它并不存在）。
            String source;
            if (closure) {
                source = rel.closure().table();
            } else {
                var nodeDs = model.dataset(rel.to()).orElse(null);
                source = nodeDs != null ? nodeDs.source()
                        : (rel.to() + " 的物理表");
            }
            String direction = f.operator() == com.liusongbo.cairn.spec.ir.Filter.Operator.IN_ANCESTORS
                    ? "ANCESTORS" : "SUBTREE";
            out.add(new Evidence.HierarchyExpansion(
                    h.concept(), direction, describe(h.seed()), source, closure));
        }
        return out;
    }

    private static String describe(com.liusongbo.cairn.spec.ir.Filter f) {
        return f.field() + " " + f.operator().name() + " " + describe(f.value());
    }

    /** 筛选值的人话描述。层级值要带上概念名与起点，否则看不出它在展开什么。 */
    private static String describe(com.liusongbo.cairn.spec.ir.Filter.Value v) {
        if (v instanceof com.liusongbo.cairn.spec.ir.Filter.Value.Text t) {
            return "'" + t.value() + "'";
        }
        if (v instanceof com.liusongbo.cairn.spec.ir.Filter.Value.Number n) {
            return String.valueOf(n.value());
        }
        if (v instanceof com.liusongbo.cairn.spec.ir.Filter.Value.Bool b) {
            return String.valueOf(b.value());
        }
        if (v instanceof com.liusongbo.cairn.spec.ir.Filter.Value.Null) {
            return "NULL";
        }
        if (v instanceof com.liusongbo.cairn.spec.ir.Filter.Value.List l) {
            return l.items().stream().map(EvidenceBuilder::describe)
                    .reduce((a, b) -> a + ", " + b).orElse("");
        }
        if (v instanceof com.liusongbo.cairn.spec.ir.Filter.Value.Hierarchy h) {
            return "「" + h.concept() + "」从 " + describe(h.seed()) + " 展开";
        }
        return String.valueOf(v);
    }
}
