package com.liusongbo.cairn.spec.plan;

import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.Field;
import com.liusongbo.cairn.spec.model.Metric;
import com.liusongbo.cairn.spec.model.SemanticModel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把查询里的名字解析到具体的 dataset 与字段/指标。
 *
 * <h2>它是「拒绝」最密集的地方</h2>
 *
 * <p>用户输入的指标名和维度名是字符串。它们可能:
 * <ul>
 *   <li>不存在 → {@link RejectionReason#UNKNOWN_REFERENCE}</li>
 *   <li>在多处定义 → {@link RejectionReason#AMBIGUOUS_FIELD}</li>
 *   <li>存在但类型不对(例如拿文本字段当时间粒度) → 拒绝</li>
 * </ul>
 *
 * <p>这三种都要拒绝,而且都要给出能行动的提示。<b>尤其不能猜</b> ——
 * 猜错的表现是一个指向错误数据的查询,它看起来完全正常。
 *
 * <h2>这个类不规划 join,只做绑定</h2>
 *
 * <p>绑定是纯解析,没有拓扑判断。规划器拿它的结果去算路径与基数。
 * 分开的好处是绑定可以单独穷举测试,不必构造整张关系图。
 */
public final class QueryBinder {

    private QueryBinder() {
    }

    /**
     * 一个已绑定的指标:它作用在哪个 dataset 上、表达式是什么、能不能跨粒度合并。
     */
    public record BoundMetric(
            String name,
            /** 指标被聚合时实际读取的 dataset。model-scoped 且跨表时为 null。 */
            String dataset,
            String expression,
            boolean additive,
            boolean isTimeRelated
    ) {}

    /**
     * 一个已绑定的维度。
     */
    public record BoundDimension(
            String name,
            String dataset,
            Field field,
            /**
             * 自关联时的角色（如 {@code dept_parent.to}）；普通维度为 null。
             * 见 ADR-0006：同一张表出现两次时，靠它区分别名。
             */
            String role
    ) {
        public BoundDimension(String name, String dataset, Field field) {
            this(name, dataset, field, null);
        }

        public boolean hasRole() {
            return role != null;
        }
    }

    /**
     * 绑定结果。{@code problems} 非空时,规划器直接拒绝。
     */
    public record Binding(
            List<BoundMetric> metrics,
            List<BoundDimension> dimensions,
            /** 已绑定的筛选字段。它们所在的表也要参与 join —— 否则 WHERE 会引用一张没连进来的表。 */
            List<BoundDimension> filters,
            List<CompileResult.Diagnostic> problems
    ) {
        public Binding {
            metrics = metrics == null ? List.of() : List.copyOf(metrics);
            dimensions = dimensions == null ? List.of() : List.copyOf(dimensions);
            filters = filters == null ? List.of() : List.copyOf(filters);
            problems = problems == null ? List.of() : List.copyOf(problems);
        }

        public boolean ok() {
            return problems.isEmpty();
        }
    }

    /**
     * 绑定一次查询。
     *
     * <p>不抛异常:所有失败都变成 {@code problems},让用户一次看到全部问题,
     * 而不是改一个重启一次。
     */
    public static Binding bind(SemanticModel model,
                               List<String> metricNames,
                               List<String> dimensionRefs) {
        return bind(model, metricNames, dimensionRefs, List.of());
    }

    public static Binding bind(SemanticModel model,
                               List<String> metricNames,
                               List<String> dimensionRefs,
                               List<com.liusongbo.cairn.spec.ir.Filter> filters) {
        return bind(model, metricNames, dimensionRefs, filters, null);
    }

    public static Binding bind(SemanticModel model,
                               List<String> metricNames,
                               List<String> dimensionRefs,
                               List<com.liusongbo.cairn.spec.ir.Filter> filters,
                               com.liusongbo.cairn.spec.ir.TimeRange timeRange) {
        List<BoundMetric> metrics = new ArrayList<>();
        List<BoundDimension> dimensions = new ArrayList<>();
        List<BoundDimension> boundFilters = new ArrayList<>();
        List<CompileResult.Diagnostic> problems = new ArrayList<>();

        // ── 指标 ──
        Map<String, String> seenMetrics = new LinkedHashMap<>();
        for (String name : metricNames) {
            if (seenMetrics.put(name, name) != null) {
                // 重复请求同一个指标是无害的(结果去重即可),但要告诉用户
                problems.add(CompileResult.Diagnostic.warn(
                        RejectionReason.INVALID_QUERY, "指标「" + name + "」重复出现，已去重"));
                continue;
            }
            Metric m = model.metric(name).orElse(null);
            if (m == null) {
                problems.add(unknownMetric(model, name));
                continue;
            }
            metrics.add(toBound(m, model));
        }

        // ── 维度 ──
        Set<String> seenDims = new LinkedHashSet<>();
        for (String ref : dimensionRefs) {
            if (!seenDims.add(ref)) {
                continue;
            }
            switch (model.lookupField(ref)) {
                case SemanticModel.FieldLookup.Found f ->
                        dimensions.add(new BoundDimension(ref, f.dataset(), f.field(), f.role()));
                case SemanticModel.FieldLookup.NotFound nf ->
                        problems.add(unknownField(model, ref));
                case SemanticModel.FieldLookup.Ambiguous a ->
                        problems.add(new CompileResult.Diagnostic(
                                RejectionReason.AMBIGUOUS_FIELD,
                                CompileResult.Diagnostic.Severity.ERROR,
                                "「" + ref + "」在多个数据集里有定义，无法确定指哪一个",
                                a.candidates()));
            }
        }

        // ── 筛选 ──
        // 筛选字段必须绑定:否则渲染阶段会生成引用一张没 join 的表的 WHERE。
        // 绑定失败的理由与维度相同 —— 不存在 / 歧义。
        java.util.LinkedHashSet<String> seenFilterFields = new java.util.LinkedHashSet<>();
        for (com.liusongbo.cairn.spec.ir.Filter f : filters) {
            if (!seenFilterFields.add(f.field())) {
                continue;
            }
            switch (model.lookupField(f.field())) {
                case SemanticModel.FieldLookup.Found found ->
                        boundFilters.add(new BoundDimension(
                                f.field(), found.dataset(), found.field(), found.role()));
                case SemanticModel.FieldLookup.NotFound nf ->
                        problems.add(unknownField(model, f.field()));
                case SemanticModel.FieldLookup.Ambiguous a ->
                        problems.add(new CompileResult.Diagnostic(
                                RejectionReason.AMBIGUOUS_FIELD,
                                CompileResult.Diagnostic.Severity.ERROR,
                                "筛选字段「" + f.field() + "」在多个数据集里有定义，无法确定指哪一个",
                                a.candidates()));
            }
        }

        // 时间范围作用在某个时间字段上，与筛选字段一样需要把它的表加入 join。
        if (timeRange != null && seenFilterFields.add(timeRange.field())) {
            switch (model.lookupField(timeRange.field())) {
                case SemanticModel.FieldLookup.Found found ->
                        boundFilters.add(new BoundDimension(
                                timeRange.field(), found.dataset(), found.field(), found.role()));
                case SemanticModel.FieldLookup.NotFound ignored -> {
                    // 由 Planner 报 INVALID_TIME_RANGE，提示更准确
                }
                case SemanticModel.FieldLookup.Ambiguous ignored -> {
                    // 同上
                }
            }
        }

        return new Binding(metrics, dimensions, boundFilters, problems);
    }

    private static BoundMetric toBound(Metric m, SemanticModel model) {
        // 模型级指标里的 AGG(dataset.metric) 先展开成被引用指标的实际表达式。
        // 展开后它与普通的 `dataset.field` 表达式走同一条渲染路径：
        // 字段都带 dataset 前缀，渲染器把前缀换成别名。
        String expression = m.isDatasetScoped()
                ? m.expression()
                : com.liusongbo.cairn.spec.model.ExpressionInspector.expandAggMetrics(
                        model.datasets(), model.metrics(), m.expression());

        // dataset-scoped 指标的 owner 就是它读的表。
        // model-scoped 指标要问「表达式里聚合了哪些表」（含 AGG 引用的指标）——
        // 恰好一张 → 就是它;零张或两张以上 → null,后续分治聚合会处理或拒绝。
        String dataset = m.owner();
        if (dataset == null) {
            Set<String> referenced = com.liusongbo.cairn.spec.model.ExpressionInspector
                    .referencedDatasets(expression, model.datasets().keySet());
            dataset = referenced.size() == 1 ? referenced.iterator().next() : null;
        }
        // 可加性要连同 AGG 引用的指标一起看：被引用指标里有 COUNT(DISTINCT) 时，
        // 外层即使写成 SUM 也不能跨粒度合并。
        boolean additive = com.liusongbo.cairn.spec.model.ExpressionInspector.isAdditive(
                model.datasets(), model.metrics(), m.name());
        return new BoundMetric(m.name(), dataset, expression, additive, false);
    }

    private static CompileResult.Diagnostic unknownMetric(SemanticModel model, String name) {
        List<String> similar = closest(model.metrics().keySet(), name);
        String msg = "模型里没有指标「" + name + "」";
        if (!similar.isEmpty()) {
            msg += "。相近的有：" + String.join("、", similar);
        }
        return new CompileResult.Diagnostic(
                RejectionReason.UNKNOWN_REFERENCE, CompileResult.Diagnostic.Severity.ERROR,
                msg, similar);
    }

    private static CompileResult.Diagnostic unknownField(SemanticModel model, String ref) {
        Set<String> allFields = new LinkedHashSet<>();
        for (Dataset d : model.datasets().values()) {
            for (Field f : d.fields()) {
                allFields.add(f.name());
            }
        }
        List<String> similar = closest(allFields, ref);
        String msg = "模型里没有字段「" + ref + "」";
        if (!similar.isEmpty()) {
            msg += "。相近的有：" + String.join("、", similar);
        }
        return new CompileResult.Diagnostic(
                RejectionReason.UNKNOWN_REFERENCE, CompileResult.Diagnostic.Severity.ERROR,
                msg, similar);
    }

    /**
     * 找出最相近的几个名字。拼写错误是 UNKNOWN_REFERENCE 的绝大多数成因,
     * 而「没有这个指标」本身不告诉用户他打错了一个字母。
     *
     * <p>用编辑距离,忽略大小写。阈值按名字长度缩放:短名字容 1 个错,长名字容 2 个。
     */
    static List<String> closest(Set<String> candidates, String target) {
        if (target == null || target.isBlank()) {
            return List.of();
        }
        String t = target.toLowerCase(java.util.Locale.ROOT);
        int maxDist = t.length() <= 4 ? 1 : 2;
        List<String> scored = new ArrayList<>();
        for (String c : candidates) {
            int d = editDistance(t, c.toLowerCase(java.util.Locale.ROOT));
            if (d > 0 && d <= maxDist) {
                scored.add(c);
            }
        }
        scored.sort(String::compareTo);
        return scored.size() > 3 ? scored.subList(0, 3) : scored;
    }

    /** 标准 Levenshtein 距离。 */
    static int editDistance(String a, String b) {
        int[] prev = new int[b.length() + 1];
        int[] curr = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            prev[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            curr[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                curr[j] = Math.min(Math.min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev;
            prev = curr;
            curr = tmp;
        }
        return prev[b.length()];
    }
}
