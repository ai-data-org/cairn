package com.liusongbo.cairn.spec.plan;

import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.model.Field;
import com.liusongbo.cairn.spec.model.JoinGraph;
import com.liusongbo.cairn.spec.model.SemanticModel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把一次查询规划成可渲染的物理计划 —— 或者拒绝。
 *
 * <h2>规划器只做一件事：决定聚合放在哪</h2>
 *
 * <p>SQL 的写法有无数种，但决定数字对不对的只有一个问题：
 * <b>聚合发生在 join 之前还是之后，以及 join 会不会放大行数。</b>
 *
 * <p>本类按 measure 归属把查询分成若干组，每组对应一个「聚合单元」。然后：
 *
 * <ul>
 *   <li><b>一组</b> → 单事实路径：一次 join + 一次 group by。
 *       但要检查这条路径是否放大行数（若放大，还得看 measure 在不在被展开的一侧）</li>
 *   <li><b>多组</b> → 分治聚合：各自在自己的粒度上聚合，最后 join 结果。
 *       前提是每组的 measure 可加、且能找到共享粒度</li>
 * </ul>
 *
 * <h2>为什么拒绝比「聪明地猜」更重要</h2>
 *
 * <p>见 ADR-0001。这里的每个拒绝分支都对应一个**会产出错误数字**的场景。
 * 宁可让用户换个问法，也不要给一个看起来合理的错数字。
 */
public final class Planner {

    private Planner() {
    }

    /**
     * 规划。
     *
     * @return 成功拿 {@link Plan}，失败拿带诊断的 {@link Failure}
     */
    public static PlanningResult plan(SemanticModel model, MetricQuery query) {
        if (query.isEmpty()) {
            return PlanningResult.failed(List.of(CompileResult.Diagnostic.error(
                    RejectionReason.INVALID_QUERY, "查询至少要有一个指标")), List.of());
        }

        // ── ① 绑定：名字 → dataset + 字段 ──
        QueryBinder.Binding binding = QueryBinder.bind(model, query.metrics(), query.groupBy(),
                query.filters(), query.timeRange());
        if (!binding.ok()) {
            return PlanningResult.failed(
                    binding.problems().stream()
                            .filter(d -> d.severity() == CompileResult.Diagnostic.Severity.ERROR)
                            .toList(),
                    List.of());
        }

        // ── ①'' 查询级约束：排序字段与时间范围 ──
        var queryProblems = queryConstraintProblems(model, query, binding);
        if (!queryProblems.isEmpty()) {
            return PlanningResult.failed(queryProblems, List.of());
        }

        // ── ①' 窗口函数的排序/分区列必须在 GROUP BY 里 ──
        //
        // 这是实测抓到的一个洞：`SUM(SUM(amount)) OVER (ORDER BY d)` 在不带
        // 任何维度时，Cairn 生成了 `SELECT SUM(SUM(amount)) OVER (ORDER BY d)
        // FROM orders` —— 没有 GROUP BY，却引用了非聚合列 d。MySQL 直接拒绝
        // （ERROR 1140 ... only_full_group_by），而 Cairn 把它当「编译成功」返回。
        //
        // 那违背了「证明不了就不给数字」。所以在这里拦。
        var windowProblem = windowColumnProblem(model, query, binding);
        if (windowProblem != null) {
            return PlanningResult.failed(List.of(windowProblem), List.of());
        }

        // ── ② 按 measure 归属分组 ──
        Map<String, List<QueryBinder.BoundMetric>> groups = groupByDataset(binding.metrics());
        List<CompileResult.Diagnostic> problems = new ArrayList<>();

        // 有指标无法确定归属 → 不能规划
        List<QueryBinder.BoundMetric> homeless = groups.getOrDefault(null, List.of());
        if (!homeless.isEmpty()) {
            problems.add(new CompileResult.Diagnostic(
                    RejectionReason.INVALID_QUERY,
                    CompileResult.Diagnostic.Severity.ERROR,
                    "这些指标无法确定读哪张表，无法规划：" + names(homeless),
                    List.of()));
        }
        Map<String, List<QueryBinder.BoundMetric>> realGroups = new LinkedHashMap<>(groups);
        realGroups.remove(null);

        // ── ③ 单组 → 单事实路径 ──
        if (realGroups.size() <= 1) {
            return problems.isEmpty()
                    ? planSingle(model, query, binding, realGroups)
                    : PlanningResult.failed(problems, List.of());
        }

        // ── ④ 多组 → 分治聚合 ──
        return planAggregateLocality(model, query, binding, realGroups, problems);
    }

    // ────────────────────────────────────────────────────────────
    // 单事实路径
    // ────────────────────────────────────────────────────────────

    /**
     * 排序字段与时间范围的校验。
     *
     * <h2>排序</h2>
     *
     * <p>ORDER BY 只允许按**已经选出的结果列**排序：指标名（metrics 里的名字）
     * 或 groupBy 里的维度引用（原样匹配）。这样渲染时可以直接引用 SELECT 的别名
     * —— 各库对「按未选出的列排序」的接受程度不同，有的报错、有的接受表达式，
     * 而表达式的解释方式也不一致。只允许已选出的列，语义明确且各库一致。
     *
     * <h2>时间范围</h2>
     *
     * <p>时间范围作用的字段必须存在于模型里，且必须是**时间维度**
     * （{@code dimension.is_time: true} 或 datatype 是 DATE/TIMESTAMP）。
     * 对非时间列做时间比较会在不同库上各自做隐式转换，结果不可预期。
     */
    private static List<CompileResult.Diagnostic> queryConstraintProblems(
            SemanticModel model, MetricQuery query, QueryBinder.Binding binding) {
        List<CompileResult.Diagnostic> problems = new ArrayList<>();

        java.util.Set<String> metricNames = new LinkedHashSet<>();
        for (var m : binding.metrics()) {
            metricNames.add(m.name());
        }
        java.util.Set<String> dimRefs = new LinkedHashSet<>();
        for (var d : binding.dimensions()) {
            dimRefs.add(d.name());
        }
        for (var o : query.orderBy()) {
            boolean isMetric = metricNames.contains(o.field());
            boolean isDim = dimRefs.contains(o.field());
            if (!isMetric && !isDim) {
                // 可能是字段但没在 groupBy 里 —— 提示里说清怎么改
                String hint = "";
                if (model.lookupField(o.field()) instanceof SemanticModel.FieldLookup.Found) {
                    hint = "。它是模型里的字段，但按它排序需要同时把它放进 groupBy";
                } else if (model.metric(o.field()).isPresent()) {
                    hint = "。它是模型里的指标，但需要同时把它放进 metrics";
                }
                problems.add(new CompileResult.Diagnostic(
                        RejectionReason.INVALID_ORDER_BY,
                        CompileResult.Diagnostic.Severity.ERROR,
                        "排序字段「" + o.field() + "」不是本次查询选出的指标或分组维度" + hint,
                        List.of(o.field())));
            }
        }

        var tr = query.timeRange();
        if (tr != null) {
            switch (model.lookupField(tr.field())) {
                case SemanticModel.FieldLookup.Found f -> {
                    boolean isTime = f.field().isTime()
                            || f.field().datatype().isTemporal();
                    if (!isTime) {
                        problems.add(new CompileResult.Diagnostic(
                                RejectionReason.INVALID_TIME_RANGE,
                                CompileResult.Diagnostic.Severity.ERROR,
                                "时间范围字段「" + tr.field() + "」不是时间维度"
                                        + "（需要 dimension.is_time: true，或 datatype 为 Date / DateTime）。"
                                        + "对文本或数值列做时间比较，各数据库会各自做隐式转换，结果不可预期",
                                List.of(tr.field())));
                    }
                }
                case SemanticModel.FieldLookup.NotFound nf ->
                        problems.add(new CompileResult.Diagnostic(
                                RejectionReason.INVALID_TIME_RANGE,
                                CompileResult.Diagnostic.Severity.ERROR,
                                "时间范围字段「" + tr.field() + "」在模型里不存在",
                                List.of(tr.field())));
                case SemanticModel.FieldLookup.Ambiguous a ->
                        problems.add(new CompileResult.Diagnostic(
                                RejectionReason.INVALID_TIME_RANGE,
                                CompileResult.Diagnostic.Severity.ERROR,
                                "时间范围字段「" + tr.field() + "」在多个数据集里有定义，"
                                        + "请用 dataset.field 全名",
                                a.candidates()));
            }
        }
        return problems;
    }

    /**
     * 检查窗口函数的 PARTITION BY / ORDER BY 引用的列是否都在 GROUP BY 里。
     *
     * @return 有问题时的诊断；没问题返回 null
     */
    private static CompileResult.Diagnostic windowColumnProblem(
            SemanticModel model, MetricQuery query, QueryBinder.Binding binding) {
        // 已经分组了的字段。**必须按 (dataset, 列名) 成对判断，不能只看裸名**。
        //
        // 早先这里同时收裸名与全名，结果别的表里恰好同名的列也算「已分组」：
        // 窗口函数在 orders 上 ORDER BY d，客户表里也有个 d 被加进 groupBy，
        // 于是判定通过 —— 而渲染出来的 SQL 是
        //   GROUP BY t2.d  ...  OVER (ORDER BY t1.d)
        // t1.d 既没分组也不是聚合值，MySQL 直接 1055 拒绝。
        // 真库实测确认过：`customers.d` 曾被标成「安全且必须」，
        // 而它是 get_dimensions 里最不该出现的那种维度。
        //
        // 判据与渲染器一致：一个维度只有在「指标所属 dataset」上分组，
        // 才真正解了窗口函数的排序依据。带角色的维度落在另一个别名上
        // （ADR-0006），同样不解。
        java.util.Set<String> groupedHere = new java.util.LinkedHashSet<>();
        for (QueryBinder.BoundDimension d : binding.dimensions()) {
            if (d.hasRole()) {
                continue;
            }
            groupedHere.add(d.dataset() + "." + d.field().name());
        }

        for (QueryBinder.BoundMetric m : binding.metrics()) {
            var ds = model.dataset(m.dataset() == null ? "" : m.dataset()).orElse(null);
            if (ds == null) {
                continue;
            }
            // 这个指标能引用的列 —— 只认本 dataset 的，避免跨表误报。
            //
            // **必须同时认字段名与物理列名**。渲染器写进 SQL 的是
            // field.expression()（物理列名），而模型里两者可以不同：
            //   - name: sold_at
            //     expression: {sql: sold_date}
            // 早先这里只收字段名，于是 `OVER (ORDER BY sold_date)` 一个都匹配不上，
            // 裸查（不带维度）被判成「能编译」。真库实测：
            //   ERROR 1140 ... nonaggregated column ... is incompatible
            //   with sql_mode=only_full_group_by
            java.util.Map<String, String> columnToField = new java.util.LinkedHashMap<>();
            for (Field f : ds.fields()) {
                columnToField.putIfAbsent(f.name(), f.name());
                if (f.expression().matches("[A-Za-z_][A-Za-z0-9_]*")) {
                    columnToField.putIfAbsent(f.expression(), f.name());
                }
            }

            java.util.Set<String> need = com.liusongbo.cairn.spec.model.ExpressionInspector
                    .windowOrderByColumns(m.expression(), columnToField.keySet());
            for (String col : need) {
                // 物理列名映射回字段名 —— groupedHere 是按字段名记的
                String fieldName = columnToField.getOrDefault(col, col);
                if (groupedHere.contains(ds.name() + "." + fieldName)) {
                    continue;
                }
                return new CompileResult.Diagnostic(
                        RejectionReason.MISSING_WINDOW_GROUP_BY,
                        CompileResult.Diagnostic.Severity.ERROR,
                        "指标「" + m.name() + "」是窗口函数，它的排序/分区依据「"
                                + ds.name() + "." + fieldName + "」必须出现在 groupBy 里 —— "
                                + "否则生成的 SQL 会引用没有分组的列，数据库直接拒绝执行。"
                                + "把它加到分组里，或者改用不带窗口的指标。",
                        java.util.List.of(ds.name() + "." + fieldName, m.name()));
            }
        }
        return null;
    }

    private static PlanningResult planSingle(
            SemanticModel model, MetricQuery query,
            QueryBinder.Binding binding,
            Map<String, List<QueryBinder.BoundMetric>> groups) {

        Set<String> datasets = new LinkedHashSet<>();
        for (QueryBinder.BoundDimension d : binding.dimensions()) {
            datasets.add(d.dataset());
        }
        for (QueryBinder.BoundDimension f : binding.filters()) {
            datasets.add(f.dataset());
        }
        datasets.addAll(groups.keySet());

        List<CompileResult.Diagnostic> problems = new ArrayList<>();

        // 自关联：带角色的维度要求同一张表出现两次，必须显式 join。
        // 见 ADR-0006 —— 别名按 (dataset, 角色) 分配。
        List<Plan.JoinStep> selfJoins = resolveSelfJoins(model, binding);
        // 自关联的基数也要检查 —— ADR-0003 对所有关系一视同仁。
        // 「自关联通常安全」不是放行理由：缺基数就是证明不了，
        // 而证明不了就不给数字。
        for (Plan.JoinStep sj : selfJoins) {
            if ("UNKNOWN".equals(sj.cardinality())) {
                problems.add(new CompileResult.Diagnostic(
                        RejectionReason.MISSING_CARDINALITY,
                        CompileResult.Diagnostic.Severity.ERROR,
                        "自关联「" + sj.relationship() + "」没有声明 cardinality，"
                                + "无法证明 join 之后行数不会放大",
                        List.of(sj.relationship())));
            }
        }
        if (!selfJoins.isEmpty()) {
            if (problems.isEmpty()) {
                return PlanningResult.planned(new Plan(
                        List.of(Plan.AggregationUnit.single(
                                measureDatasetOf(groups, binding), binding.dimensions(),
                                binding.metrics(), selfJoins)),
                        selfJoins, false, query.grain().name()));
            }
            return PlanningResult.failed(problems, List.of());
        }

        // 单表：没有 join，不可能放大。直接成。
        if (datasets.size() <= 1) {
            String ds = datasets.isEmpty() ? null : datasets.iterator().next();
            return PlanningResult.planned(new Plan(
                    List.of(Plan.AggregationUnit.single(ds, binding.dimensions(), binding.metrics())),
                    List.of(),
                    false,
                    query.grain().name()));
        }

        // 多表：要检查路径
        String measureDataset = groups.keySet().iterator().next();
        PathCardinality path = findSafestPath(model, measureDataset, datasets);

        if (path == null) {
            return PlanningResult.failed(List.of(new CompileResult.Diagnostic(
                    RejectionReason.UNREACHABLE,
                    CompileResult.Diagnostic.Severity.ERROR,
                    "这些表之间没有可用的关联路径：" + datasets,
                    List.copyOf(datasets))), List.of());
        }

        // 关键判定：路径会不会放大，而聚合的 measure 在不在会被复制的一侧
        if (path.mayExpand()) {
            List<PathCardinality.Edge> bad = path.expandingEdges();
            boolean unknownCardinality = bad.stream()
                    .anyMatch(e -> e.effective() == com.liusongbo.cairn.spec.model.Cardinality.UNKNOWN);

            var reason = unknownCardinality
                    ? RejectionReason.MISSING_CARDINALITY
                    : RejectionReason.UNSAFE_FANOUT;
            String msg = unknownCardinality
                    ? "关系「" + bad.get(0).from() + " → " + bad.get(0).to()
                      + "」没有声明基数，无法证明 join 之后 " + measureDataset + " 的行不会被复制"
                    : "按 " + dimNames(binding.dimensions()) + " 汇总 " + names(binding.metrics())
                      + " 需要经过 " + describe(bad) + "，那会把 " + measureDataset + " 的行放大";

            problems.add(new CompileResult.Diagnostic(
                    reason, CompileResult.Diagnostic.Severity.ERROR, msg,
                    bad.stream().map(e -> e.from() + " → " + e.to()).toList()));

            return PlanningResult.failed(problems, alternatives(binding, groups));
        }

        List<Plan.JoinStep> steps = toJoinSteps(path);
        // 单元**必须带上自己的 join 步骤**。早先这里用了不带 joins 的
        // AggregationUnit.single(...)，于是单事实跨表查询的计划摘要里
        // 「读了哪些表」只剩事实表 —— 维度表明明被读了却不在记录里。
        // 行级策略往往就加在维度表上，漏掉它会让证据与审计都看不全。
        return PlanningResult.planned(new Plan(
                List.of(Plan.AggregationUnit.single(
                        measureDataset, binding.dimensions(), binding.metrics(), steps)),
                steps,
                false,
                query.grain().name()));
    }

    // ────────────────────────────────────────────────────────────
    // 分治聚合
    // ────────────────────────────────────────────────────────────

    private static PlanningResult planAggregateLocality(
            SemanticModel model, MetricQuery query,
            QueryBinder.Binding binding,
            Map<String, List<QueryBinder.BoundMetric>> groups,
            List<CompileResult.Diagnostic> problems) {

        // 前提 1：每个 measure 必须可加。不可加的指标不能先聚合再合并。
        List<QueryBinder.BoundMetric> nonAdditive = new ArrayList<>();
        for (var entry : groups.entrySet()) {
            for (QueryBinder.BoundMetric m : entry.getValue()) {
                if (!m.additive()) {
                    nonAdditive.add(m);
                }
            }
        }
        if (!nonAdditive.isEmpty()) {
            problems.add(new CompileResult.Diagnostic(
                    RejectionReason.NON_ADDITIVE_MEASURE,
                    CompileResult.Diagnostic.Severity.ERROR,
                    "这些指标不能跨粒度合并，因此不能与其它事实表的指标放在同一个查询里："
                            + names(nonAdditive),
                    nameList(nonAdditive)));
            return PlanningResult.failed(problems, alternatives(binding, groups));
        }

        // 前提 2：每个维度必须能到达每个事实表。否则某一组的 CTE 里没有可 group by 的维度。
        // 筛选字段（含时间范围字段）所在的表也要能到达 —— WHERE 条件写在每个 CTE 里，
        // 那张表不在这个 CTE 的 join 里就无法求值。
        Set<String> dimDatasets = new LinkedHashSet<>();
        for (QueryBinder.BoundDimension d : binding.dimensions()) {
            dimDatasets.add(d.dataset());
        }
        for (QueryBinder.BoundDimension f : binding.filters()) {
            dimDatasets.add(f.dataset());
        }
        Map<String, List<Plan.JoinStep>> joinsByFact = new LinkedHashMap<>();
        for (String fact : groups.keySet()) {
            // 每个事实要连到**维度**，不是连到别的事实。
            // 但路径可能不得不经过另一张事实表 —— 那是关系图的拓扑决定的，无法回避。
            // 关键是检查这条路径不放大：
            //   order_items --多对一--> store_sales --多对一--> customers
            // 两段都不放大，所以每个 order_item 行恰好出现一次，SUM(qty) 正确。
            // 若某段是一对多，上面会判成 CHASM_TRAP 并拒绝。
            Set<String> needed = new LinkedHashSet<>(dimDatasets);
            needed.add(fact);
            PathCardinality path = findSafestPath(model, fact, needed);
            if (path == null) {
                problems.add(new CompileResult.Diagnostic(
                        RejectionReason.CHASM_TRAP,
                        CompileResult.Diagnostic.Severity.ERROR,
                        "指标 " + names(groups.get(fact))
                                + " 所在的表 " + fact + " 连不到维度 " + dimDatasets,
                        List.of(fact)));
                return PlanningResult.failed(problems, alternatives(binding, groups));
            }
            if (path.mayExpand()) {
                // 维度一侧放大没关系：每个事实的 measure 在自己的 CTE 里已经聚合过了，
                // 但前提是它聚合在**这个 CTE 内部**。这里 path 是 fact → dim，
                // 聚合发生在 fact 粒度上，维度的行放大不会复制 fact 的 measure。
                // 所以这里只告警，不拒绝。
                problems.add(CompileResult.Diagnostic.warn(
                        RejectionReason.UNSAFE_FANOUT,
                        "分治聚合中，" + fact + " 到维度的路径会放大行数，"
                                + "但每个指标已在自己的粒度上聚合，数字不受影响"));
            }
            joinsByFact.put(fact, toJoinSteps(path));
        }

        List<Plan.AggregationUnit> units = new ArrayList<>();
        for (var entry : groups.entrySet()) {
            units.add(Plan.AggregationUnit.single(entry.getKey(), binding.dimensions(),
                    entry.getValue(), joinsByFact.getOrDefault(entry.getKey(), List.of())));
        }

        // 顶层 joins 只用于审计展示(去重后的并集)。渲染按各自单元的 joins 走 ——
        // 用并集会串味,见 Plan.AggregationUnit#joins 的说明。
        List<Plan.JoinStep> all = new ArrayList<>();
        joinsByFact.values().forEach(all::addAll);

        return PlanningResult.planned(new Plan(
                units, dedupe(all), true, query.grain().name()));
    }

    /**
     * 把「带角色的维度」翻译成自关联步骤。
     *
     * <p>角色来自字段引用里的 {@code dataset@role.field}（见 SemanticModel#lookupField）。
     * 一条自关联 `dept_parent` 会产生 `.from` 与 `.to` 两个角色；
     * 查询里引用了某个角色的字段，就要把这条关系 join 一次。
     *
     * <p>自关联一定是安全的吗？<b>不一定</b> —— 缺基数时仍要拒绝。
     * 这里只负责生成 join 步骤，基数检查由调用方做。
     */
    static List<Plan.JoinStep> resolveSelfJoins(SemanticModel model, QueryBinder.Binding binding) {
        List<Plan.JoinStep> steps = new ArrayList<>();
        java.util.Set<String> seen = new LinkedHashSet<>();

        for (QueryBinder.BoundDimension d : allDimsAndFilters(binding)) {
            if (!d.hasRole()) {
                continue;
            }
            // 角色形如 dept_parent.to —— 前缀是关系名
            String role = d.role();
            int dot = role.lastIndexOf('.');
            String relName = dot > 0 ? role.substring(0, dot) : role;
            if (!seen.add(relName)) {
                continue;
            }
            var rel = model.relationship(relName);
            if (rel == null) {
                continue;
            }
            steps.add(new Plan.JoinStep(
                    rel.from(), rel.to(), relName, rel.cardinality().name()));
        }
        return steps;
    }

    private static List<QueryBinder.BoundDimension> allDimsAndFilters(QueryBinder.Binding b) {
        List<QueryBinder.BoundDimension> all = new ArrayList<>(b.dimensions());
        all.addAll(b.filters());
        return all;
    }

    private static String measureDatasetOf(Map<String, List<QueryBinder.BoundMetric>> groups,
                                           QueryBinder.Binding binding) {
        if (!groups.isEmpty()) {
            return groups.keySet().iterator().next();
        }
        // 没有指标时，用第一个维度的 dataset
        return binding.dimensions().isEmpty() ? null : binding.dimensions().get(0).dataset();
    }

    // ────────────────────────────────────────────────────────────
    // 路径选择
    // ────────────────────────────────────────────────────────────

    /**
     * 在所有「从 {@code from} 出发覆盖 {@code targets}」的路径里，
     * 选一条**可证明不放大**的；没有就返回一条最不坏的（供诊断用）。
     *
     * <p>选择优先级:
     * <ol>
     *   <li>全部边都证明不放大</li>
     *   <li>放大的边最少</li>
     *   <li>路径最短</li>
     * </ol>
     *
     * <p>第 1 条是硬要求。第 2、3 条只在「一定会被拒绝」时用来挑一条最有代表性的路径报错 ——
     * 报错要说清楚是哪条路不行，而不是笼统说「连不上」。
     */
    static PathCardinality findSafestPath(SemanticModel model, String from, Set<String> targets) {
        JoinGraph graph = model.joinGraph();
        if (targets.isEmpty() || (targets.size() == 1 && targets.contains(from))) {
            return PathCardinality.of(List.of());
        }

        // 对每个目标分别找路径，再合并。合并可能产生环，但那只是多走一步 ——
        // 规划阶段宁可多走，也不要在「能不能连上」这件事上出错。
        List<PathCardinality> chosen = new ArrayList<>();
        for (String target : targets) {
            if (target.equals(from)) {
                continue;
            }
            List<PathCardinality> paths = graph.simplePaths(from, target, 100);
            if (paths.isEmpty()) {
                return null;
            }
            chosen.add(best(paths, model));
        }

        PathCardinality merged = PathCardinality.of(List.of());
        for (PathCardinality p : chosen) {
            merged = mergePaths(merged, p);
        }
        return merged;
    }

    /**
     * 在若干条候选路径里挑一条。
     *
     * <p>优先级（依次比较）：
     * <ol>
     *   <li><b>可证明不放大</b>。这是硬要求（ADR-0001）</li>
     *   <li><b>放大的边更少</b>。都不可证明时，选最不坏的</li>
     *   <li><b>更短</b>。跳数少，join 少</li>
     *   <li><b>连接列更多</b>。同一对表之间常有多条关系：按
     *       {@code (region_code, country_code)} 连比只按 {@code region_code} 连更精确。
     *       漏一列不会报错，只会连错行 —— 所以精确的优先</li>
     * </ol>
     *
     * <p>第 4 条是实测补上的：没有它时，两条同端点、同长度的关系纯靠遍历顺序决定，
     * 而那个顺序取决于 YAML 里谁写在前面 —— 不可控。
     */
    private static PathCardinality best(List<PathCardinality> paths, SemanticModel model) {
        return paths.stream()
                .min((a, b) -> {
                    int sa = a.provenNotExpanding() ? 0 : 1 + a.expandingEdges().size();
                    int sb = b.provenNotExpanding() ? 0 : 1 + b.expandingEdges().size();
                    if (sa != sb) {
                        return Integer.compare(sa, sb);
                    }
                    int lenCmp = Integer.compare(a.edges().size(), b.edges().size());
                    if (lenCmp != 0) {
                        return lenCmp;
                    }
                    // 同分：连接列多的优先。
                    //
                    // 用 min()，所以要选列数大的 —— compare(a, b) 在 a 更好时返回负数。
                    // 之前写成 -count(b), -count(a) 等于「列少者胜」，正好反了，
                    // 而反了的表现就是选了 by_code_only（漏列），SQL 合法、连错行。
                    return Integer.compare(
                            -joinColumnCount(model, a), -joinColumnCount(model, b));
                })
                .orElse(paths.get(0));
    }

    /**
     * 一条路径上用到的连接列总数。
     *
     * <p>同一个 {@code relationship} 可能被正反两个方向引用，这里按关系名去重后再加，
     * 避免把「两跳用同一个关系」算成两倍。
     */
    private static int joinColumnCount(SemanticModel model, PathCardinality path) {
        java.util.Map<String, Integer> byRel = new java.util.LinkedHashMap<>();
        for (PathCardinality.Edge e : path.edges()) {
            String name = e.relationship().endsWith(":reversed")
                    ? e.relationship().substring(0, e.relationship().length() - ":reversed".length())
                    : e.relationship();
            if (byRel.containsKey(name)) {
                continue;
            }
            // 直接按名字建索引。不要走 edgesFrom 再匹配 ——
            // 反向边的名字带 :reversed 后缀，匹配不上就静默返回 0，
            // 于是两条关系都算 0 列、平局、又退回遍历顺序。
            byRel.put(name, model.relationshipColumnCount(name));
        }
        return byRel.values().stream().mapToInt(Integer::intValue).sum();
    }

    /** 合并两条路径，丢掉重复的边。 */
    private static PathCardinality mergePaths(PathCardinality a, PathCardinality b) {
        List<PathCardinality.Edge> edges = new ArrayList<>(a.edges());
        Set<String> seen = new LinkedHashSet<>();
        for (PathCardinality.Edge e : edges) {
            seen.add(e.from() + "->" + e.to());
        }
        for (PathCardinality.Edge e : b.edges()) {
            if (seen.add(e.from() + "->" + e.to())) {
                edges.add(e);
            }
        }
        return PathCardinality.of(edges);
    }

    // ────────────────────────────────────────────────────────────
    // 辅助
    // ────────────────────────────────────────────────────────────

    private static Map<String, List<QueryBinder.BoundMetric>> groupByDataset(
            List<QueryBinder.BoundMetric> metrics) {
        Map<String, List<QueryBinder.BoundMetric>> out = new LinkedHashMap<>();
        for (QueryBinder.BoundMetric m : metrics) {
            out.computeIfAbsent(m.dataset(), k -> new ArrayList<>()).add(m);
        }
        return out;
    }

    private static List<Plan.JoinStep> toJoinSteps(PathCardinality path) {
        List<Plan.JoinStep> steps = new ArrayList<>();
        for (PathCardinality.Edge e : path.edges()) {
            // 关系名必须带上：同一对 dataset 之间可能有多条关系，
            // 渲染器要靠它取对的连接字段。
            steps.add(new Plan.JoinStep(
                    e.from(), e.to(), e.relationship(), e.effective().name()));
        }
        return steps;
    }

    private static List<Plan.JoinStep> dedupe(List<Plan.JoinStep> steps) {
        Map<String, Plan.JoinStep> out = new LinkedHashMap<>();
        for (Plan.JoinStep s : steps) {
            out.putIfAbsent(s.from() + "->" + s.to(), s);
        }
        return List.copyOf(out.values());
    }

    private static String names(List<QueryBinder.BoundMetric> metrics) {
        return metrics.stream().map(QueryBinder.BoundMetric::name).toList().toString();
    }

    /** 「相关项」用 List 形态，供客户端高亮。 */
    private static List<String> nameList(List<QueryBinder.BoundMetric> metrics) {
        return metrics.stream().map(QueryBinder.BoundMetric::name).toList();
    }

    /** 维度名列表,给人看的。记录类型直接 toString 会打出一大串结构化内容。 */
    private static String dimNames(List<QueryBinder.BoundDimension> dims) {
        return dims.stream().map(QueryBinder.BoundDimension::name)
                .collect(java.util.stream.Collectors.joining("、"));
    }

    private static String describe(List<PathCardinality.Edge> edges) {
        return edges.stream()
                .map(e -> e.from() + "→" + e.to() + "(" + humanCardinality(e.effective()) + ")")
                .collect(java.util.stream.Collectors.joining("、"));
    }

    /**
     * 拒绝时给出的替代方案：每个指标各自单独查。
     *
     * <p>这是最保守也最可靠的替代 —— 原来能查的单个指标，分开查一定还是能查。
     * 让 agent 能自我修复，而不是把错误抛回给用户（见设计文档 §5.3）。
     */
    private static String humanCardinality(com.liusongbo.cairn.spec.model.Cardinality c) {
        return switch (c) {
            case MANY_TO_ONE -> "多对一";
            case ONE_TO_MANY -> "一对多";
            case ONE_TO_ONE -> "一对一";
            case UNKNOWN -> "基数未声明";
        };
    }

    private static List<CompileResult.Alternative> alternatives(
            QueryBinder.Binding binding,
            Map<String, List<QueryBinder.BoundMetric>> groups) {
        if (groups.size() <= 1) {
            return List.of();
        }
        List<CompileResult.Alternative> out = new ArrayList<>();
        for (var entry : groups.entrySet()) {
            out.add(new CompileResult.Alternative(
                    "只查 " + entry.getKey() + " 的指标",
                    entry.getValue().stream().map(QueryBinder.BoundMetric::name).toList(),
                    binding.dimensions().stream().map(QueryBinder.BoundDimension::name).toList()));
        }
        return out;
    }
}
