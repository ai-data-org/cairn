package com.liusongbo.cairn.spec;

import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.auth.RowScope;
import com.liusongbo.cairn.spec.emit.RenderedSql;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.emit.SqlRenderer;
import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.Field;
import com.liusongbo.cairn.spec.model.Metric;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.plan.CompileResult;
import com.liusongbo.cairn.spec.plan.Evidence;
import com.liusongbo.cairn.spec.plan.EvidenceBuilder;
import com.liusongbo.cairn.spec.plan.Plan;
import com.liusongbo.cairn.spec.plan.PlanningResult;
import com.liusongbo.cairn.spec.plan.QueryPlan;
import com.liusongbo.cairn.spec.plan.Planner;
import com.liusongbo.cairn.spec.plan.RejectionReason;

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
     * @param policy  权限策略。传 {@link com.liusongbo.cairn.spec.auth.Policies#denyAll()} 表示全拒
     * @param who     谁在查
     */
    public static CompileResult compile(SemanticModel model, MetricQuery query,
                                        SqlDialect dialect, AccessPolicy policy, Principal who) {
        return compile(model, query, dialect, policy, who,
                com.liusongbo.cairn.spec.ir.ConceptClosure.none());
    }

    /**
     * 编译，带概念闭包（本体层）。
     *
     * <p>{@code closure} 决定「按父概念筛选」是否自动展开成子概念。
     * 传 {@link com.liusongbo.cairn.spec.ir.ConceptClosure#none()} 表示不展开 ——
     * 与上一个重载等价。
     *
     * <p>展开发生在**权限检查之后、规划之前**：先确认「他能用这个字段」
     * （对象级），再展开成 {@code IN (...)} —— 顺序反过来的话，
     * 展开出来的子概念可能包含他没权限的值。
     */
    public static CompileResult compile(SemanticModel model, MetricQuery query,
                                        SqlDialect dialect, AccessPolicy policy, Principal who,
                                        com.liusongbo.cairn.spec.ir.ConceptClosure closure) {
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
        List<Filter> expanded = com.liusongbo.cairn.spec.ir.OntologyExpansion.expand(
                model, closure, query.filters());
        MetricQuery withClosure = expanded == query.filters()
                ? query
                : new MetricQuery(query.metrics(), query.groupBy(), expanded,
                        query.grain(), query.timeRange(), query.orderBy(), query.limit());

        // ②a 层级筛选的可编译性。**必须在规划之前**判：规划会用筛选字段所在的表
        // 算路径，而层级筛选真正读的是**另一张表**（层级关系的端点）。先判清楚
        // 有没有这张表可读，规划才有意义。
        List<CompileResult.Diagnostic> hierarchyProblems =
                checkHierarchies(model, withClosure, dialect);
        if (!hierarchyProblems.isEmpty()) {
            return new CompileResult.Rejected(hierarchyProblems, List.of());
        }

        // 行级过滤与查询条件合并。策略条件是 AND 关系，调用方无法绕过。
        //
        // **只合并「查询会触及的表」上的策略条件。** 之前是把全模型的
        // Restricted 都拼进来，后果是：只看 orders 的查询，会因为策略对
        // customers 设了区域限制而被迫 join customers —— 数字对，但白连
        // 一张表。真正的语义是「你能看哪些行」应当作用在你要读的行上，
        // 而你要读哪些表，几个约束就已经决定了：指标、维度、筛选。
        Set<String> candidate = datasetsNamedBy(model, withClosure);
        RowFilters rowFilters = mergeRowFilters(withClosure, access, candidate, model);
        if (!rowFilters.diagnostics().isEmpty()) {
            return new CompileResult.Rejected(rowFilters.diagnostics(), List.of());
        }
        MetricQuery guarded = rowFilters.query();

        // ③ 规划。
        PlanningResult planned = Planner.plan(model, guarded);
        if (!(planned instanceof PlanningResult.Planned p)) {
            var failure = (PlanningResult.Failure) planned;
            return new CompileResult.Rejected(failure.diagnostics(), failure.alternatives());
        }

        // ③a 规划带进了新的表？那些表上的行级条件补上，重新规划一次。
        // 只可能多 join、不可能少 join，所以不会漏过滤。
        RowFilters remaining = withRemainingRowFilters(guarded, p.plan(), access, candidate, model);
        if (!remaining.diagnostics().isEmpty()) {
            return new CompileResult.Rejected(remaining.diagnostics(), List.of());
        }
        if (remaining.query() != guarded) {
            guarded = remaining.query();
            planned = Planner.plan(model, guarded);
            if (!(planned instanceof PlanningResult.Planned p2)) {
                var failure = (PlanningResult.Failure) planned;
                return new CompileResult.Rejected(failure.diagnostics(), failure.alternatives());
            }
            p = p2;
        }

        // ③' 行级拒绝：在**实际会读到的表**上判 Denied。
        //
        // 为什么不在 checkAccess 里对全集判：模型里任何一张表没权限就
        // 整个查询被拒，会让「一张表没配策略」变成「所有查询都不能用」——
        // 那比不判更糟。Denied 的语义是「这张表你一行都看不到」，
        // 所以只对查询真正触及的表生效。
        //
        // 触及的表 = 计划里所有聚合单元的 factDataset 与维度来源。
        // 这里用计划而不是原始查询，因为 join 路径可能带进中间表 ——
        // 那些表上的 Denied 如果被忽略，join 结果会缺行（更危险的是
        // 与外连接结合时行数对不上）。所以一律检查。
        List<CompileResult.Diagnostic> rowDenials = new ArrayList<>();
        for (String ds : touchedDatasets(model, p.plan(), guarded.filters(), guarded.timeRange())) {
            if (access.scopeOf(ds).deniesEverything()) {
                rowDenials.add(new CompileResult.Diagnostic(
                        RejectionReason.ROW_SCOPE_DENIED,
                        CompileResult.Diagnostic.Severity.ERROR,
                        "策略判定你在表「" + ds + "」上没有任何可见行，无法查询",
                        List.of(ds)));
            }
        }
        if (!rowDenials.isEmpty()) {
            return new CompileResult.Rejected(rowDenials, List.of());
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
        QueryPlan planSummary = toQueryPlan(p.plan(), guarded);
        // 证据在这里算 —— 输入全是这次编译真的用过的东西（计划、权限上下文、
        // 诊断）。**不重新规划**：重算一遍可能与编译器得出不同结论，
        // 那时证据就在说谎，而且说得很有道理。
        Evidence evidence = EvidenceBuilder.build(model, guarded, planSummary,
                access, p.plan().units(), p.warnings());
        return new CompileResult.Compiled(
                sql.sql(), sql.params(), p.plan(), planSummary, p.warnings(), evidence);
    }

    /**
     * 层级筛选能不能编译。
     *
     * <h2>为什么这两件事分开检查</h2>
     *
     * <p><b>方言不支持</b>与<b>模型没声明</b>都是拒绝，但修的人不同：
     * 前者是运维（换库或预展开），后者是模型作者（补声明）。合成一条
     * 「层级筛选不可用」，两种人都不知道该做什么。
     *
     * <p>顺序也是有意的：先说方言。换库这件事比补声明更根本 ——
     * 在一个连递归都做不到的库上补声明，补完了依然用不了。
     */
    private static List<CompileResult.Diagnostic> checkHierarchies(
            SemanticModel model, MetricQuery query, SqlDialect dialect) {
        List<CompileResult.Diagnostic> out = new ArrayList<>();
        for (Filter f : query.filters()) {
            if (!(f.value() instanceof Filter.Value.Hierarchy h)) {
                continue;
            }
            String dir = f.operator() == Filter.Operator.IN_ANCESTORS
                    ? "往上（祖先）" : "往下（子树）";
            // 闭包表是递归的**替代路径**，不是补充。声明了它就不再需要递归，
            // 所以方言能力这一关对前者不成立 —— 否则「给 Doris 配了闭包表」
            // 也照样被拒，那让闭包表失去了唯一的存在理由。
            boolean viaClosure = model.hierarchyOf(h.concept()) != null
                    && model.hierarchyOf(h.concept()).hasClosure();
            if (!viaClosure && !dialect.supportsRecursiveCte()) {
                out.add(new CompileResult.Diagnostic(
                        RejectionReason.RECURSION_UNSUPPORTED,
                        CompileResult.Diagnostic.Severity.ERROR,
                        "「" + f.field() + "」用了层级筛选，但目标库「" + dialect.name()
                                + "」不支持递归查询。层级展开必须靠递归 CTE（它自身又是"
                                + "唯一能表达「任意深度」的写法），所以这条查询在这个库上做不到。"
                                + "要在这个库上用层级筛选，请给这条层级关系配一张"
                                + "预先展开的闭包表（closure）",
                        List.of(f.field(), h.concept())));
                continue;
            }
            if (model.hierarchyOf(h.concept()) == null) {
                out.add(new CompileResult.Diagnostic(
                        RejectionReason.HIERARCHY_UNBOUND,
                        CompileResult.Diagnostic.Severity.ERROR,
                        "概念「" + h.concept() + "」上的层级筛选展开不了：模型里没有哪条关系声明"
                                + "它是这个概念上的父子关系。不能退化成只匹配 "
                                + describeSeed(h.seed()) + "—— 你要的是" + dir
                                + "一整片，只筛一个值会得到一个偏小的、看起来正常的数字",
                        List.of(f.field(), h.concept())));
                continue;
            }
            // 锚点不是节点主键：递归用那一列当节点身份，不唯一时两个节点
            // 会被并成一个 —— 展开的是另一棵树，而数字看起来正常。
            //
            // 体检也报这一条（HIERARCHY_ANCHOR），但那里是「发布前提醒」；
            // 这里是「查询时拒绝」。两个都要：有人会跳过体检直接发布，
            // 而一旦发出去，错的数字就没有任何地方会拦它了。
            var hierRel = model.hierarchyOf(h.concept());
            var hierDs = model.dataset(hierRel.to()).orElse(null);
            String anchorCol = hierRel.toFields().get(0);
            if (hierDs != null && !hierDs.primaryKey().isEmpty()
                    && !hierDs.primaryKey().contains(anchorCol)) {
                out.add(new CompileResult.Diagnostic(
                        RejectionReason.HIERARCHY_ANCHOR,
                        CompileResult.Diagnostic.Severity.ERROR,
                        "层级关系「" + hierRel.name() + "」用「" + hierDs.name() + "." + anchorCol
                                + "」当节点身份，但它不是主键。那一列不唯一时，"
                                + "层级展开会把不同节点并成一个 —— 得到的是另一棵树",
                        List.of(f.field(), h.concept(), hierRel.name())));
                continue;
            }
            // 起点与节点标识列类型不匹配：库里会做隐式转换继续跑，
            // 而结果通常是空集或错误匹配。那看起来像「这棵树是空的」。
            var binding = com.liusongbo.cairn.spec.ir.HierarchyBinding
                    .resolve(model, h, f.operator().name(), f.field());
            if (binding.isPresent() && !typeCompatible(binding.get().keyType(), h.seed())) {
                out.add(new CompileResult.Diagnostic(
                        RejectionReason.HIERARCHY_UNBOUND,
                        CompileResult.Diagnostic.Severity.ERROR,
                        "层级筛选的起点与「" + binding.get().keyColumn() + "」类型不匹配："
                                + "起点是" + describeSeed(h.seed()) + "，那一列是 "
                                + binding.get().keyType(),
                        List.of(f.field(), h.concept())));
            }
        }
        return out;
    }

    /**
     * 起点值能不能和标识列比。
     *
     * <h2>为什么「宽松一点」反而危险</h2>
     *
     * <p>直觉上是「别误拒」，但层级筛选里宽松的代价不对称：
     *
     * <ul>
     *   <li>文本列上给数字：MySQL 会把两边都转成数字，{@code 'd2'} 变成 0。
     *       锚点一行都匹配不上，结果只含种子（而种子也是空的）——
     *       也就是**空集**。用户看到「这个部门下面没有数据」，
     *       而真相是他筛错了类型</li>
     *   <li>数字列上给文本：多数库报错，少数库静默转成 0，同样匹配不上</li>
     * </ul>
     *
     * <p>所以只放行两类：类型一致，或模型压根没写 datatype（{@link Field.LogicalType#UNKNOWN}）。
     * 后者不能拒 —— 缺元数据不等于值错，拒了会让人以为「层级功能必须写 datatype」。
     */
    private static boolean typeCompatible(Field.LogicalType type, Filter.Value seed) {
        if (type == Field.LogicalType.UNKNOWN) {
            return true;
        }
        if (type.isNumeric()) {
            return seed instanceof Filter.Value.Number;
        }
        if (type == Field.LogicalType.BOOLEAN) {
            return seed instanceof Filter.Value.Bool;
        }
        // STRING / DATE / TIMESTAMP：只接受文本。
        // 时间列上的层级在这里没有意义，但它至少能比 —— 拒绝的是类型错配本身。
        return seed instanceof Filter.Value.Text;
    }

    private static String describeSeed(Filter.Value seed) {
        return switch (seed) {
            case Filter.Value.Text t -> "「" + t.value() + "」";
            case Filter.Value.Number n -> String.valueOf(n.value());
            case Filter.Value.Bool b -> String.valueOf(b.value());
            default -> String.valueOf(seed);
        };
    }

    /**
     * 计划里实际会读到的 dataset 集合。
     *
     * <p>取每个聚合单元的 factDataset、它的维度与筛选来源、以及 join 路径上的
     * 所有端点。中间表也要算 —— 它被 join 进来就会影响行集。
     */
    private static Set<String> touchedDatasets(SemanticModel model, Plan plan) {
        return touchedDatasets(model, plan, List.of(), null);
    }

    /**
     * 计划里实际会读到的 dataset 集合，含层级筛选读的那张树表。
     *
     * <p>层级递归 CTE 直接读树表 —— 它不在计划里（计划只懂 join），
     * 所以必须单独补。漏了它的后果是「用户在树表上没有可见行」这件事
     * 被忽略，而层级筛选恰恰是唯一能从那张表里取信息的方式。
     */
    private static Set<String> touchedDatasets(SemanticModel model, Plan plan,
                                               List<Filter> filters) {
        return touchedDatasets(model, plan, filters, null);
    }

    private static Set<String> touchedDatasets(SemanticModel model, Plan plan,
                                               List<Filter> filters,
                                               com.liusongbo.cairn.spec.ir.TimeRange timeRange) {
        Set<String> out = new LinkedHashSet<>();
        if (timeRange != null
                && model.lookupField(timeRange.field())
                instanceof SemanticModel.FieldLookup.Found tf) {
            out.add(tf.dataset());
        }
        for (Plan.AggregationUnit u : plan.units()) {
            if (u.factDataset() != null) {
                out.add(u.factDataset());
            }
            for (com.liusongbo.cairn.spec.plan.QueryBinder.BoundDimension d : u.dimensions()) {
                out.add(d.dataset());
            }
            for (Plan.JoinStep j : u.joins()) {
                out.add(j.from());
                out.add(j.to());
            }
        }
        // 单元之间的 join（分治聚合时把各 CTE 连起来）也要算
        for (Plan.JoinStep j : plan.joins()) {
            out.add(j.from());
            out.add(j.to());
        }
        // 层级筛选的树表
        for (Filter f : filters) {
            String tree = hierarchyDataset(model, f);
            if (tree != null) {
                out.add(tree);
            }
        }
        return out;
    }

    /** 没有权限时的便捷入口：直接全拒。 */
    public static CompileResult compile(SemanticModel model, MetricQuery query, SqlDialect dialect) {
        return compile(model, query, dialect,
                com.liusongbo.cairn.spec.auth.Policies.denyAll(), Principal.anonymous());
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
        //
        // 注意：这里**只收集作用域与脱敏信息，不做拒绝判断**（Denied 稍后按
        // 实际触及的表判定）。见下方「为什么 Denied 不能在全集上判」。
        //
        // 传指标上下文：同一张表上不同指标的可见范围可以不同（例如
        // revenue 对所有人、margin 只对华东）。读这张表的指标由表达式里的
        // 引用算出 —— 见 {@link #metricsReading}。
        Set<String> touched = new LinkedHashSet<>(model.datasets().keySet());
        for (String ds : touched) {
            Dataset d = model.datasets().get(ds);
            if (d == null) {
                continue;
            }
            // 有指标读这张表 → 走带上下文的重载；没有（只提供维度）→ 走按表的重载。
            // 分开调用是刻意的：空 metrics 若也走上下文入口，策略容易误读成
            // 「本次查询没有敏感指标」。见 AccessPolicy 的方法注释。
            //
            // 行级与列级都用同一个 ctx —— 它们回答的是同一个问题
            // 「这次查询在这个主体眼里是什么样」，不该有两套上下文。
            AccessPolicy.MetricContext ctx = metricsReading(model, query.metrics(), ds);
            boolean hasMetrics = !ctx.metrics().isEmpty();
            RowScope scope = hasMetrics
                    ? policy.rowScope(who, model, d, ctx)
                    : policy.rowScope(who, model, d);
            scopes.put(ds, scope);
            Set<String> m = hasMetrics
                    ? policy.maskedFields(who, model, d, ctx)
                    : policy.maskedFields(who, model, d);
            if (m != null && !m.isEmpty()) {
                masked.put(ds, Set.copyOf(m));
            }
        }

        // 时间范围字段：与筛选字段同等对待 —— 它的 dataset 要能用，且不能是脱敏列。
        if (query.timeRange() != null
                && model.lookupField(query.timeRange().field())
                instanceof SemanticModel.FieldLookup.Found tf) {
            Dataset d = model.dataset(tf.dataset()).orElse(null);
            if (d != null && !policy.canUseDataset(who, model, d).allows()) {
                denials.add(forbiddenOrUnknown(query.timeRange().field(), "字段"));
            }
        }

        // 筛选字段的脱敏检查。
        //
        // **必须在这里拦，不能留给渲染器**：渲染器只看到一条条的 Filter，
        // 而脱敏列做筛选的泄露不在 SQL 形状上 —— 它生成的是完全合法的
        // `WHERE t.x = ?`。真正的危害是调用方反复筛不同的值、看返回行数，
        // 从而二分查找出这一列的内容。列没出现，但值被问出来了。
        //
        // 维度那条路径（{@link RejectionReason#MASKED_DIMENSION}）在渲染器里拦，
        // 因为那时才知道哪些字段进了 GROUP BY。筛选在权限阶段就知道，就地拦。
        for (com.liusongbo.cairn.spec.ir.Filter f : query.filters()) {
            var lookup = model.lookupField(f.field());
            if (!(lookup instanceof SemanticModel.FieldLookup.Found found)) {
                // 字段不存在：交给规划器报 UNKNOWN_REFERENCE，那里的提示更准
                // （会附相近名字）。这里不抢它的活。
                continue;
            }
            Set<String> maskedInDataset = masked.getOrDefault(found.dataset(), Set.of());
            if (maskedInDataset.contains(found.field().name())) {
                denials.add(new CompileResult.Diagnostic(
                        RejectionReason.MASKED_FILTER,
                        CompileResult.Diagnostic.Severity.ERROR,
                        "字段「" + found.dataset() + "." + found.field().name()
                                + "」对你已脱敏，不能作为筛选条件 —— "
                                + "反复用不同的值筛选、看返回行数，就能反推出这一列的内容",
                        List.of(found.dataset() + "." + found.field().name())));
            }
        }

        if (query.timeRange() != null
                && model.lookupField(query.timeRange().field())
                instanceof SemanticModel.FieldLookup.Found tf) {
            Set<String> maskedInDataset = masked.getOrDefault(tf.dataset(), Set.of());
            if (maskedInDataset.contains(tf.field().name())) {
                denials.add(new CompileResult.Diagnostic(
                        RejectionReason.MASKED_FILTER,
                        CompileResult.Diagnostic.Severity.ERROR,
                        "字段「" + tf.dataset() + "." + tf.field().name()
                                + "」对你已脱敏，不能作为时间范围条件 —— "
                                + "反复用不同的时间范围筛选、看返回行数，就能反推出这一列的内容",
                        List.of(tf.dataset() + "." + tf.field().name())));
            }
        }

        if (!denials.isEmpty()) {
            return new AccessContext(scopes, masked, denials);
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

    /** 合并行级条件的结果：要么得到查询，要么得到拒绝诊断。 */
    private record RowFilters(MetricQuery query, List<CompileResult.Diagnostic> diagnostics) {
    }

    /**
     * 合并行级条件的**第一步**：只对候选表做。
     *
     * <p>候选表 = 指标所属表、分组维度所在表、**用户自己写的筛选**所在表。
     * 这些是「用户明确要读的数据」—— 你要看它们的行，就得按它们上能看什么来收窄。
     *
     * <p><b>不能等看全模型。</b> 策略对某张表设了区域限制，不代表
     * 「问任何指标都要连那张表」。见 {@link #withRemainingRowFilters}。
     */
    private static RowFilters mergeRowFilters(MetricQuery query, AccessContext access,
                                              Set<String> candidate, SemanticModel model) {
        List<CompileResult.Diagnostic> diagnostics = new ArrayList<>();
        Set<String> applied = new LinkedHashSet<>();
        List<Filter> merged = new ArrayList<>(query.filters());

        for (String ds : candidate) {
            RowScope scope = access.scopeOf(ds);
            if (!(scope instanceof RowScope.Restricted r)) {
                continue;
            }
            applied.add(ds);
            for (Filter f : r.filters()) {
                // 条件必须落在本表上。落在别的表上，说明策略写错了 ——
                // 静默加进去会把一张不在规划里的表拖进 join，且条件可能错误匹配。
                String owner = owningDataset(model, f);
                if (owner == null) {
                    diagnostics.add(new CompileResult.Diagnostic(
                            RejectionReason.POLICY_MISCONFIGURED,
                            CompileResult.Diagnostic.Severity.ERROR,
                            "策略在表「" + ds + "」上的过滤条件引用了模型里不存在的字段："
                                    + f.field(),
                            List.of(ds, f.field())));
                    continue;
                }
                if (!owner.equals(ds)) {
                    diagnostics.add(new CompileResult.Diagnostic(
                            RejectionReason.POLICY_MISCONFIGURED,
                            CompileResult.Diagnostic.Severity.ERROR,
                            "策略在表「" + ds + "」上的过滤条件引用了另一张表的字段："
                                    + f.field() + "。行级条件只能按本表的字段写",
                            List.of(ds, f.field())));
                    continue;
                }
                // 用户自己已经写了同一个条件时不再追加。
                //
                // 重复的 AND 不改变结果，但渲染出的 SQL 里会出现
                // `dept_id = ? AND dept_id = ?` 两个一样的条件 —— 用户会怀疑
                // 是不是有一个判断写错了。策略的作用是**收窄**，条件已经窄在
                // 这里时就没有第二次可施加的。
                if (merged.contains(f)) {
                    continue;
                }
                merged.add(f);
            }
        }

        MetricQuery q = new MetricQuery(query.metrics(), query.groupBy(), merged,
                query.grain(), query.timeRange(), query.orderBy(), query.limit());
        return new RowFilters(q, diagnostics);
    }

    /**
     * 合并行级条件的**第二步**：规划之后再补剩下的。
     *
     * <h2>为什么分两步</h2>
     *
     * <p>join 路径可能带进用户没提过的中间表。那些表的行也会影响结果
     * （尤其外连接时行数对不上），所以它们上的行级条件也必须生效。
     * 但如果一开始就合并全模型的条件，未参与查询的表会被强行拉进 join ——
     * 数字对，但白连一张表。
     *
     * <p>所以：先按「用户要读的」收窄，规划出真实触及的表，再对**多出来的**
     * 表补条件，然后重新规划一次。这一步只可能多 join，不可能少 join，
     * 所以不会漏掉任何该过滤的行。
     *
     * @param applied 第一步已经合并过的表，不再重复
     */
    private static RowFilters withRemainingRowFilters(MetricQuery guarded, Plan plan,
                                                       AccessContext access,
                                                       Set<String> applied,
                                                       SemanticModel model) {
        Set<String> extra = new LinkedHashSet<>();
        for (String ds : touchedDatasets(model, plan, guarded.filters(), guarded.timeRange())) {
            if (!applied.contains(ds)
                    && access.scopeOf(ds) instanceof RowScope.Restricted) {
                extra.add(ds);
            }
        }
        if (extra.isEmpty()) {
            return new RowFilters(guarded, List.of());
        }

        List<CompileResult.Diagnostic> diagnostics = new ArrayList<>();
        List<Filter> merged = new ArrayList<>(guarded.filters());
        for (String ds : extra) {
            var r = (RowScope.Restricted) access.scopeOf(ds);
            for (Filter f : r.filters()) {
                String owner = owningDataset(model, f);
                if (owner == null || !owner.equals(ds)) {
                    diagnostics.add(new CompileResult.Diagnostic(
                            RejectionReason.POLICY_MISCONFIGURED,
                            CompileResult.Diagnostic.Severity.ERROR,
                            "策略在表「" + ds + "」上的过滤条件不能用本表的字段表达："
                                    + f.field(),
                            List.of(ds, f.field())));
                    continue;
                }
                if (merged.contains(f)) {
                    continue;
                }
                merged.add(f);
            }
        }
        MetricQuery q = new MetricQuery(guarded.metrics(), guarded.groupBy(), merged,
                guarded.grain(), guarded.timeRange(), guarded.orderBy(), guarded.limit());
        return new RowFilters(q, diagnostics);
    }

    /** 一个筛选条件作用在哪张 dataset 上。字段不存在时返回 null。 */
    private static String owningDataset(SemanticModel model, Filter f) {
        var lookup = model.lookupField(f.field());
        return lookup instanceof SemanticModel.FieldLookup.Found found
                ? found.dataset() : null;
    }

    /**
     * 本次查询里读某张表的指标。
     *
     * <h2>怎么判定「读这张表」</h2>
     *
     * <p>指标可能在表达式里读多张表（model-scoped 的跨表指标），所以不能只看 owner：
     *
     * <ul>
     *   <li>dataset-scoped 指标：owner 就是它读的表</li>
     *   <li>model-scoped 指标：看表达式里出现了哪些 {@code dataset.} 前缀
     *       （{@link com.liusongbo.cairn.spec.model.ExpressionInspector#referencedDatasets}）。
     *       两边都算 —— 宁可多算一个指标进上下文，让策略更保守</li>
     * </ul>
     *
     * <p>返回空表示**没有指标读这张表**（它只提供维度）。那时策略应当
     * 走不带上下文的那个重载 —— 默认实现就是这么委托的。
     */
    private static AccessPolicy.MetricContext metricsReading(SemanticModel model,
                                                             List<String> metricNames,
                                                             String dataset) {
        List<String> names = new ArrayList<>();
        java.util.Map<String, Metric> defs = new java.util.LinkedHashMap<>();
        for (String name : metricNames) {
            Metric m = model.metric(name).orElse(null);
            if (m == null) {
                // 指标不存在时 checkAccess 已经记过拒绝，这里不重复报
                continue;
            }
            boolean reads;
            if (m.isDatasetScoped()) {
                reads = dataset.equals(m.owner());
            } else {
                reads = com.liusongbo.cairn.spec.model.ExpressionInspector
                        .referencedDatasetsOfMetric(model.datasets(), model.metrics(), name)
                        .contains(dataset);
            }
            if (reads) {
                names.add(name);
                defs.put(name, m);
            }
        }
        return new AccessPolicy.MetricContext(names, defs);
    }

    /**
     * 查询名义上点名的表：指标所属表 + 维度所在表 + 用户自己筛选的字段所在表。
     *
     * <p>不含 join 中间表 —— 那些要靠规划之后才知道。
     */
    private static Set<String> datasetsNamedBy(SemanticModel model, MetricQuery query) {
        Set<String> out = new LinkedHashSet<>();
        for (String m : query.metrics()) {
            model.metric(m)
                    .flatMap(metric -> model.ownerOf(metric))
                    .ifPresent(out::add);
        }
        for (String ref : query.groupBy()) {
            var lookup = model.lookupField(ref);
            if (lookup instanceof SemanticModel.FieldLookup.Found found) {
                out.add(found.dataset());
            }
        }
        if (query.timeRange() != null
                && model.lookupField(query.timeRange().field())
                instanceof SemanticModel.FieldLookup.Found tf) {
            out.add(tf.dataset());
        }
        for (Filter f : query.filters()) {
            String owner = owningDataset(model, f);
            if (owner != null) {
                out.add(owner);
            }
            // 层级筛选还**读另一张表**（层级关系的端点）。不算进来的话，
            // 那张表上的行级条件不会生效 —— 用户能通过「筛一棵树」
            // 间接看到他没有权限的那部分层级数据。
            String treeOwner = hierarchyDataset(model, f);
            if (treeOwner != null) {
                out.add(treeOwner);
            }
        }
        return out;
    }

    /**
     * 层级筛选要读的 dataset。不是层级筛选时返回 null。
     *
     * <p>绑定解不出来时也返回 null —— 那种情况 {@link #checkHierarchies}
     * 已经拒绝了，这里不重复报。
     */
    private static String hierarchyDataset(SemanticModel model, Filter f) {
        if (!(f.value() instanceof Filter.Value.Hierarchy h)) {
            return null;
        }
        var rel = model.hierarchyOf(h.concept());
        return rel == null ? null : rel.to();
    }

    private static com.liusongbo.cairn.spec.plan.QueryPlan toQueryPlan(Plan plan, MetricQuery query) {
        List<com.liusongbo.cairn.spec.plan.QueryPlan.DatasetAccess> accesses = new ArrayList<>();
        for (Plan.AggregationUnit u : plan.units()) {
            if (u.factDataset() != null) {
                accesses.add(new com.liusongbo.cairn.spec.plan.QueryPlan.DatasetAccess(
                        u.factDataset(), u.factDataset(),
                        com.liusongbo.cairn.spec.plan.QueryPlan.DatasetAccess.Role.MEASURE_SOURCE));
            }
        }
        // 维度表也要登记。它们确实被读了 —— 只记事实表会让「这次读了哪些表」
        // 漏掉跨表查询里最关键的那一半（行级策略往往就加在维度表上）。
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        accesses.forEach(a -> seen.add(a.dataset()));
        for (Plan.AggregationUnit u : plan.units()) {
            for (var j : u.joins()) {
                if (seen.add(j.to())) {
                    accesses.add(new com.liusongbo.cairn.spec.plan.QueryPlan.DatasetAccess(
                            j.to(), j.to(),
                            com.liusongbo.cairn.spec.plan.QueryPlan.DatasetAccess.Role.DIMENSION_SOURCE));
                }
            }
        }
        List<com.liusongbo.cairn.spec.plan.QueryPlan.JoinStep> joins = plan.joins().stream()
                .map(j -> new com.liusongbo.cairn.spec.plan.QueryPlan.JoinStep(
                        j.from(), j.to(), j.relationship(), j.cardinality()))
                .toList();
        return new com.liusongbo.cairn.spec.plan.QueryPlan(
                accesses, joins, plan.aggregateLocality(), plan.grain(),
                query.orderBy(), query.timeRange());
    }
}
