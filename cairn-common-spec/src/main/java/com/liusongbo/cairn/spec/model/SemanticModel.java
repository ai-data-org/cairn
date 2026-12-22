package com.liusongbo.cairn.spec.model;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 一份可编译的语义模型：不可变、构造时完成全部静态校验、之后只读线程安全。
 *
 * <h2>构造失败就是加载失败</h2>
 *
 * <p>不存在「加载成功了但有三分之一是坏的」这种状态。所有引用完整性
 * （关系端点存在、字段存在、名字不冲突）都在构造时校验，任何一条不过就抛异常。
 *
 * <p>理由：一个半残的模型会编译出**看起来正常**的查询 —— 例如某个关系因为
 * 笔误指向了不存在的 dataset，如果只是跳过它，规划器就会认为「这两张表不连通」
 * 并给出一个听起来合理但实际是配置错误的拒绝。
 */
public final class SemanticModel {

    private final String name;
    private final Map<String, Dataset> datasets;
    private final Map<String, Metric> metrics;
    private final JoinGraph joinGraph;
    /** 关系名 → 连接列数。用于路径选择的决胜（复合键优先）。 */
    private final Map<String, Integer> joinColumnCounts;
    /** 全部关系（正向，不含反向后缀）。层级边从这里找。 */
    private final List<Relationship> relationships;

    public SemanticModel(String name, List<Dataset> datasets, List<Metric> metrics,
                         List<Relationship> relationships) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("模型名不能为空");
        }
        this.name = name;

        Map<String, Dataset> ds = new LinkedHashMap<>();
        for (Dataset d : datasets == null ? List.<Dataset>of() : datasets) {
            if (ds.put(d.name(), d) != null) {
                throw new IllegalArgumentException("dataset 重名：" + d.name());
            }
        }
        if (ds.isEmpty()) {
            throw new IllegalArgumentException("模型里没有 dataset");
        }
        this.datasets = Map.copyOf(ds);

        Map<String, Metric> ms = new LinkedHashMap<>();
        for (Metric m : metrics == null ? List.<Metric>of() : metrics) {
            if (ms.put(m.name(), m) != null) {
                throw new IllegalArgumentException("指标重名：" + m.name());
            }
            if (m.isDatasetScoped() && !ds.containsKey(m.owner())) {
                throw new IllegalArgumentException(
                        "指标「" + m.name() + "」声明的所属 dataset 不存在：" + m.owner());
            }
        }
        this.metrics = Map.copyOf(ms);
        validateAggCalls(ds, ms);

        List<Relationship> rels = relationships == null ? List.of() : relationships;
        for (Relationship r : rels) {
            if (!ds.containsKey(r.from())) {
                throw new IllegalArgumentException(
                        "关系「" + r.name() + "」的 from 指向不存在的 dataset：" + r.from());
            }
            if (!ds.containsKey(r.to())) {
                throw new IllegalArgumentException(
                        "关系「" + r.name() + "」的 to 指向不存在的 dataset：" + r.to());
            }
            validateJoinFields(r);
        }
        validateHierarchies(rels);
        this.relationships = List.copyOf(rels);
        this.joinGraph = JoinGraph.of(rels);

        Map<String, Integer> counts = new java.util.LinkedHashMap<>();
        for (Relationship r : rels) {
            counts.put(r.name(), r.fromFields().size());
        }
        this.joinColumnCounts = Map.copyOf(counts);
    }

    /**
     * 校验指标表达式里的 {@code AGG(...)} 调用（Ossie 规范规则 6/7/9）。
     *
     * <h2>允许的形式</h2>
     *
     * <ul>
     *   <li>model-scoped 指标里 {@code AGG(dataset.metric)}：{@code dataset} 存在、
     *       {@code metric} 是它自己的 dataset-scoped 指标、不带 {@code FILTER}。
     *       编译时展开成被引用指标的表达式（见
     *       {@link ExpressionInspector#expandAggMetrics}）</li>
     * </ul>
     *
     * <h2>一律拒绝的形式（加载失败，fail-closed）</h2>
     *
     * <ul>
     *   <li>{@code AGG} 实参不是 {@code dataset.metric} 形态</li>
     *   <li>{@code AGG} 带 {@code FILTER (WHERE ...)}</li>
     *   <li>对 model-scoped 指标用 {@code AGG}</li>
     *   <li>dataset-scoped 指标里用 {@code AGG}：规范允许 {@code AGG(source.measure)}
     *       但那只在 {@code source} 是 measure relation 时成立。Cairn 的
     *       {@code source} 是物理表名，不解析 measure relation —— 规范规则 9 明确
     *       允许消费者拒绝它不支持的 source 形态，且<b>不得把 AGG 替换成普通聚合</b>。
     *       静默当成普通 SUM 会得到一个看起来正常的数字，所以这里直接拒绝</li>
     *   <li>model-scoped 指标里用不带 {@code AGG} 的 {@code dataset.metric} 直接引用
     *       指标（指向的若是同 dataset 的指标名而非字段名）</li>
     * </ul>
     */
    private static void validateAggCalls(Map<String, Dataset> datasets, Map<String, Metric> metrics) {
        for (Metric m : metrics.values()) {
            String expr = m.expression();
            java.util.List<ExpressionInspector.AggCall> calls;
            try {
                calls = ExpressionInspector.aggCalls(expr);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(
                        "指标「" + m.name() + "」的 AGG 调用括号不配对：" + expr);
            }
            for (var call : calls) {
                if (call.hasFilter()) {
                    throw new IllegalArgumentException(
                            "指标「" + m.name() + "」的 AGG 调用带了 FILTER 子句：" + expr
                                    + "。Ossie 规定 AGG 不能带 FILTER (WHERE ...)");
                }
                String[] ref = ExpressionInspector.parseAggArgument(call.argument());
                if (ref == null) {
                    throw new IllegalArgumentException(
                            "指标「" + m.name() + "」的 AGG 实参「" + call.argument()
                                    + "」不合法：必须是 dataset.metric 形态（" + expr + "）");
                }
                String dsName = ref[0];
                String metricName = ref[1];
                if (!m.isDatasetScoped()) {
                    // model-scoped：只能 AGG(dataset.metric)，且被引用的是该 dataset 的 dataset-scoped 指标
                    Metric refM = metrics.get(metricName);
                    if (!datasets.containsKey(dsName)) {
                        throw new IllegalArgumentException(
                                "指标「" + m.name() + "」的 AGG(" + call.argument()
                                        + ") 引用了不存在的 dataset：" + dsName);
                    }
                    if (refM == null) {
                        throw new IllegalArgumentException(
                                "指标「" + m.name() + "」的 AGG(" + call.argument()
                                        + ") 引用了不存在的指标：" + metricName);
                    }
                    if (!refM.isDatasetScoped() || !dsName.equals(refM.owner())) {
                        throw new IllegalArgumentException(
                                "指标「" + m.name() + "」的 AGG(" + call.argument()
                                        + ") 必须引用 " + dsName + " 自己的 dataset-scoped 指标"
                                        + (refM.isDatasetScoped()
                                        ? "（「" + metricName + "」属于 " + refM.owner() + "）"
                                        : "（「" + metricName + "」是 model-scoped 指标，不能用 AGG 引用）"));
                    }
                    if (refM.name().equals(m.name())) {
                        throw new IllegalArgumentException(
                                "指标「" + m.name() + "」的 AGG 调用引用了自己");
                    }
                } else {
                    throw new IllegalArgumentException(
                            "指标「" + m.name() + "」是 dataset-scoped 指标，不能用 AGG("
                                    + call.argument() + ")。Ossie 只在 source 是 measure relation 时"
                                    + "允许 dataset-scoped 的 AGG(source.measure)；Cairn 的 source "
                                    + "是物理表，不解析 measure relation，因此不支持 —— "
                                    + "不会把它当成普通聚合悄悄替换");
                }
            }
            // model-scoped 指标：禁止裸引用 dataset-scoped 指标（dataset.metric 写法）。
            // 规则 4：dataset 内字段名与指标名不重名，所以按名字能区分。
            if (!m.isDatasetScoped()) {
                for (String dsName : datasets.keySet()) {
                    Dataset d = datasets.get(dsName);
                    for (Metric other : metrics.values()) {
                        if (!other.isDatasetScoped() || !dsName.equals(other.owner())
                                || other.name().equals(m.name())) {
                            continue;
                        }
                        if (d != null && d.field(other.name()) != null) {
                            continue; // 与字段重名：按字段解释（Ossie 规则 4 说不会发生）
                        }
                        // 检查表达式里是否出现 dataset.metric（且不在 AGG(...) 内）
                        String stripped = stripAggCallsForCheck(expr);
                        java.util.regex.Pattern p = java.util.regex.Pattern.compile(
                                "(?<![\\w.])" + java.util.regex.Pattern.quote(dsName)
                                        + "\\s*\\.\\s*" + java.util.regex.Pattern.quote(other.name())
                                        + "(?![\\w])");
                        if (p.matcher(stripped).find()) {
                            throw new IllegalArgumentException(
                                    "指标「" + m.name() + "」直接引用了 dataset-scoped 指标「"
                                            + dsName + "." + other.name() + "」。Ossie 规定必须写成 "
                                            + "AGG(" + dsName + "." + other.name() + ")");
                        }
                    }
                }
            }
        }
        // 循环引用检查：AGG 引用链不能成环（如 a -> AGG(ds.b), b -> AGG(ds.a)）
        for (Metric m : metrics.values()) {
            if (!m.isDatasetScoped()) {
                checkAggCycle(metrics, m.name(), new java.util.LinkedHashSet<>());
            }
        }
    }

    private static void checkAggCycle(Map<String, Metric> metrics, String name,
                                      java.util.Set<String> stack) {
        if (!stack.add(name)) {
            throw new IllegalArgumentException(
                    "指标「" + name + "」的 AGG 引用形成循环：" + stack);
        }
        Metric m = metrics.get(name);
        if (m != null && !m.isDatasetScoped()) {
            for (String ref : ExpressionInspector.referencedAggMetrics(m.expression())) {
                Metric rm = metrics.get(ref);
                if (rm != null && rm.isDatasetScoped()) {
                    checkAggCycle(metrics, ref, stack);
                }
            }
        }
        stack.remove(name);
    }

    /** 把 AGG(...) 的调用区间替换成占位（用于检查裸指标引用）。 */
    private static String stripAggCallsForCheck(String expr) {
        try {
            var calls = ExpressionInspector.aggCalls(expr);
            if (calls.isEmpty()) {
                return expr;
            }
            StringBuilder sb = new StringBuilder(expr);
            for (int i = calls.size() - 1; i >= 0; i--) {
                var c = calls.get(i);
                sb.replace(c.start(), c.end(), "0");
            }
            return sb.toString();
        } catch (IllegalArgumentException e) {
            return expr;
        }
    }

    /**
     * 层级边的约束。
     *
     * <h2>为什么在这里拒绝，而不是等查询时再说</h2>
     *
     * <p>层级查询展开时会生成一段递归 CTE。它的两个锚点
     * （{@code SELECT seed.parent_id} 与 {@code JOIN ON child.parent_id = tree.key}）
     * 要求在两边都能取到「父列」。声明得不完整时，那两个位置会有一个取空 ——
     * 生成的是语法合法的 SQL，但递归项永远匹配不上，结果是**只有种子自己**。
     *
     * <p>那正是这个项目一直在防的失败模式：数字看着像真的，实际少了一整棵子树。
     * 所以在这里就拒绝加载。
     */
    private void validateHierarchies(List<Relationship> rels) {
        Map<String, String> byConcept = new java.util.LinkedHashMap<>();
        for (Relationship r : rels) {
            if (!r.isHierarchy()) {
                // 闭包表只在层级边上有意义：它回答的是「谁是谁的后代」。
                // 普通关系上挂着它，说明作者想写的是 hierarchy 但漏了 ——
                // 而那个漏洞不会让查询失败，只会让层级筛选找不到绑定，
                // 用户看到「模型没配层级」，而他明明配了。
                if (r.closure() != null) {
                    throw new IllegalArgumentException(
                            "关系「" + r.name() + "」声明了闭包表但没有 hierarchy。"
                                    + "闭包表只用于层级边，请同时补上 hierarchy");
                }
                continue;
            }
            String c = r.hierarchy();
            String prev = byConcept.put(c, r.name());
            if (prev != null) {
                // 一个概念上有两条层级边，「按这个概念找父子列」就没有唯一答案。
                // 任选一条会让「哪条生效」取决于声明顺序 —— 那不可接受。
                throw new IllegalArgumentException(
                        "概念「" + c + "」上声明了两条层级关系：「" + prev + "」与「"
                                + r.name() + "」。一个概念只能有一条父子边");
            }
            if (r.fromFields().size() != 1 || r.toFields().size() != 1) {
                // 复合键的层级边在语义上成立（比如 (org, dept) 复合父子），
                // 但这一版不实现：递归项要按列对齐，复合键会多出一层
                // 「哪一列是键、哪一列是父指针」的判断，而那需要更多元数据。
                // 明确不支持，比悄悄只取第一列好。
                throw new IllegalArgumentException(
                        "层级关系「" + r.name() + "」必须恰好一对列（子外键 → 父主键），"
                                + "复合键的层级暂不支持");
            }
            if (!r.from().equals(r.to())) {
                throw new IllegalArgumentException(
                        "层级关系「" + r.name() + "」必须是自关联（from 与 to 指向同一个 dataset），"
                                + "现在 from=" + r.from() + "、to=" + r.to());
            }
            if (r.closure() != null) {
                // 闭包表存的是「层级标识列」的取值。它若等于节点自己的表，
                // 查询会变成「从闭包表里读闭包表」—— 那多半是把 table 写成了
                // dataset 名而不是那张预先展开的表。明确拒绝，而不是让它跑出空集。
                if (r.closure().table().equalsIgnoreCase(r.to())) {
                    throw new IllegalArgumentException(
                            "层级关系「" + r.name() + "」的闭包表指向了节点表本身（"
                                    + r.closure().table() + "）。闭包表应当是一张"
                                    + "预先展开好的独立表，如 dw.dept_closure");
                }
            }
        }
    }

    /** 某个概念的层级边。没有返回 null。 */
    public Relationship hierarchyOf(String concept) {
        for (Relationship r : relationships()) {
            if (r.isHierarchy() && r.hierarchy().equals(concept)) {
                return r;
            }
        }
        return null;
    }

    private void validateJoinFields(Relationship r) {
        Dataset from = datasets.get(r.from());
        Dataset to = datasets.get(r.to());
        for (String f : r.fromFields()) {
            if (from.field(f) == null) {
                throw new IllegalArgumentException(
                        "关系「" + r.name() + "」的 from 字段不存在：" + r.from() + "." + f);
            }
        }
        for (String f : r.toFields()) {
            if (to.field(f) == null) {
                throw new IllegalArgumentException(
                        "关系「" + r.name() + "」的 to 字段不存在：" + r.to() + "." + f);
            }
        }
    }

    public String name() {
        return name;
    }

    public Map<String, Dataset> datasets() {
        return datasets;
    }

    public Map<String, Metric> metrics() {
        return metrics;
    }

    public JoinGraph joinGraph() {
        return joinGraph;
    }

    /** 全部关系声明（正向）。 */
    public List<Relationship> relationships() {
        return relationships;
    }

    /**
     * 一条关系用了几列连接。找不到返回 0。
     *
     * <p>路径选择用它做决胜：同一对 dataset 之间常有多条关系，
     * 连接列多的更精确（漏一列不会报错，只会连错行）。
     */
    /** 按名字取关系。找不到返回 null。 */
    public Relationship relationship(String name) {
        for (var ds : datasets.keySet()) {
            for (var e : joinGraph.edgesFrom(ds)) {
                if (e.relationship().name().equals(name)) {
                    return e.relationship();
                }
            }
        }
        return null;
    }

    public int relationshipColumnCount(String relationshipName) {
        return joinColumnCounts.getOrDefault(relationshipName, 0);
    }

    public Optional<Dataset> dataset(String name) {
        return Optional.ofNullable(datasets.get(name));
    }

    public Optional<Metric> metric(String name) {
        return Optional.ofNullable(metrics.get(name));
    }

    /**
     * 一个指标被聚合时实际作用在哪个 dataset 上。
     *
     * <p>dataset-scoped 指标直接用自己的 owner。model-scoped 指标（跨 dataset 的表达式）
     * 无法从类型上判定，返回空 —— 这类指标在第一版不支持参与分治聚合判定，
     * 编译器会据此拒绝，而不是猜一个 owner。
     */
    public Optional<String> ownerOf(Metric m) {
        return m.isDatasetScoped() ? Optional.of(m.owner()) : Optional.empty();
    }

    /**
     * 按名字找字段：「field」只在唯一时返回，「dataset.field」始终精确。
     *
     * <p>歧义时返回 {@link FieldLookup.Ambiguous} 而不是任选一个 —— 见 ADR-0001。
     */
    public FieldLookup lookupField(String reference) {
        // 三种写法：
        //   field              唯一时用
        //   dataset.field      精确
        //   dataset@role.field 自关联的某一侧（ADR-0006），role 由关系名派生
        int at = reference.indexOf('@');
        int dot = reference.lastIndexOf('.');
        if (at > 0 && dot > at && dot < reference.length() - 1) {
            String dsName = reference.substring(0, at);
            String role = reference.substring(at + 1, dot);
            String fieldName = reference.substring(dot + 1);
            Dataset d = datasets.get(dsName);
            Field f = d == null ? null : d.field(fieldName);
            return f == null
                    ? new FieldLookup.NotFound(reference)
                    : new FieldLookup.Found(dsName, f, role);
        }
        if (dot > 0 && dot < reference.length() - 1) {
            String dsName = reference.substring(0, dot);
            String fieldName = reference.substring(dot + 1);
            Dataset d = datasets.get(dsName);
            if (d == null) {
                return new FieldLookup.NotFound(reference);
            }
            Field f = d.field(fieldName);
            return f == null
                    ? new FieldLookup.NotFound(reference)
                    : new FieldLookup.Found(dsName, f, null);
        }

        Map<String, Field> hits = new HashMap<>();
        for (Dataset d : datasets.values()) {
            Field f = d.field(reference);
            if (f != null) {
                hits.put(d.name(), f);
            }
        }
        return switch (hits.size()) {
            case 0 -> new FieldLookup.NotFound(reference);
            case 1 -> {
                Map.Entry<String, Field> e = hits.entrySet().iterator().next();
                yield new FieldLookup.Found(e.getKey(), e.getValue(), null);
            }
            default -> new FieldLookup.Ambiguous(reference, List.copyOf(hits.keySet()));
        };
    }

    /** 字段查找结果。 */
    public sealed interface FieldLookup {
        /**
         * 找到了。
         *
         * @param role 自关联时的角色（如 {@code dept_parent.to}）；普通字段为 null。
         *             见 ADR-0006：同一张表在 SQL 里出现两次，靠角色区分别名
         */
        record Found(String dataset, Field field, String role) implements FieldLookup {
            public boolean hasRole() {
                return role != null;
            }
        }


        record NotFound(String reference) implements FieldLookup {}

        record Ambiguous(String reference, List<String> candidates) implements FieldLookup {}
    }
}
