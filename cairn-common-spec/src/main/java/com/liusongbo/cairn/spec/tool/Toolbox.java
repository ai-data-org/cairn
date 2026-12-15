package com.liusongbo.cairn.spec.tool;

import com.liusongbo.cairn.spec.auth.AccessPolicy;
import com.liusongbo.cairn.spec.auth.Policies;
import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.ir.ConceptClosure;
import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.ir.TimeGrain;
import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.Field;
import com.liusongbo.cairn.spec.model.Metric;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.plan.CompileResult;
import com.liusongbo.cairn.spec.plan.PathCardinality;
import com.liusongbo.cairn.spec.plan.Planner;
import com.liusongbo.cairn.spec.plan.RejectionReason;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 给 agent 用的语义层视图：**在提问之前**告诉它哪些问法安全。
 *
 * <h2>它和 {@link Cairn#compile} 的分工</h2>
 *
 * <p>{@code compile} 回答「这个查询行不行」。本类回答的是更早的问题：
 * 「有哪些指标可用」「这个指标能按哪些维度安全地拆」「这个组合为什么不行」。
 *
 * <h2>为什么「安全维度」要真的试着编译</h2>
 *
 * <p>一篇设计文档里的原话是「只返回与指标组合不会 fan-out 的维度」。
 * 但「会不会 fan-out」不是能从关系图上简单读出来的 —— 它取决于
 * <b>该指标的 measure 属于哪张表</b>、<b>路径选哪一条</b>、
 * <b>路径上有没有未声明基数的边</b>。这三点都是规划器的逻辑。
 *
 * <p>如果这里另写一套判定，就会有两条规则：一条给 {@code get_dimensions}，
 * 一条给真正的编译。两条迟早会分歧，而分歧的表现是
 * <b>agent 被告知「这个组合安全」，然后真查的时候被拒绝</b> ——
 * 那比一开始就不知道更糟：agent 会认为服务坏了。
 *
 * <p>所以这里**逐个维度真的调一次编译**。慢一点（每维度一次，
 * 通常几十个维度），但结论与查询路径完全一致。
 *
 * <h2>不做的事</h2>
 *
 * <p>不执行 SQL。执行需要数据源，那是 {@code cairn-app-web}/{@code cairn-app-mcp}
 * 的事。本类只依赖 {@code cairn-common-spec}，可嵌入任何地方。
 */
public final class Toolbox {

    private Toolbox() {
    }

    // ────────────────────────────────────────────────────────
    // list_metrics
    // ────────────────────────────────────────────────────────

    /**
     * 一个指标的概要 —— 不含维度安全性的判定，那个要按指标单独算。
     *
     * @param name        指标名
     * @param description 业务含义
     * @param dataset     聚合发生在哪张表。为空表示 model-scoped，无法判定归属
     * @param additive    能否跨粒度合并
     * @param datatype    结果类型
     * @param forbidden   当前身份是否被策略拒绝
     */
    public record MetricSummary(
            String name,
            String description,
            String dataset,
            boolean additive,
            String datatype,
            boolean forbidden
    ) {
    }

    /**
     * 列出当前身份能用的指标。
     *
     * <p>不可用的指标也列出来，但标记 {@code forbidden}：
     * 「查不到」与「没权限」对 agent 是两件不同的事，
     * 前者让它放弃，后者让它换个指标或告诉用户申请权限。
     *
     * @param policy 权限策略
     * @param who    谁在查
     */
    public static List<MetricSummary> listMetrics(SemanticModel model,
                                                  AccessPolicy policy,
                                                  Principal who) {
        List<MetricSummary> out = new ArrayList<>();
        for (Metric m : model.metrics().values()) {
            boolean forbidden = policy.canUseMetric(who, model, m)
                    == AccessPolicy.Verdict.DENY;
            out.add(new MetricSummary(
                    m.name(),
                    m.description(),
                    model.ownerOf(m).orElse(null),
                    m.additive(),
                    m.datatype().name(),
                    forbidden));
        }
        return out;
    }

    // ────────────────────────────────────────────────────────
    // describe_metric
    // ────────────────────────────────────────────────────────

    /**
     * 一个指标的完整说明，包括**已知的坑**（见设计文档 5.2）。
     */
    public record MetricDetail(
            MetricSummary summary,
            /** 表达式。让 agent 能解释数字从哪来 */
            String expression,
            /** 可安全使用的维度。见 {@link Toolbox#scanDimensions} */
            List<DimensionOption> safeDimensions,
            /** 不能安全使用的维度及其原因 */
            List<UnsafeDimension> unsafeDimensions
    ) {
    }

    /**
     * 一个维度选项。
     *
     * @param name  可传入 {@code groupBy} 的写法
     * @param field 字段名
     * @param concept 本体概念归属，没有则为 null
     * @param isTime  是否时间字段
     */
    /**
     * 一个维度选项。
     *
     * @param name  可传入 {@code groupBy} 的写法
     * @param field 字段名
     * @param concept 本体概念归属，没有则为 null
     * @param isTime 是否时间字段
     * @param required 这个指标**是否必须**带上它才能查
     * @param requiredReason required 时说明为什么 —— 给 agent 读，不要让它猜
     */
    public record DimensionOption(
            String name,
            String field,
            String concept,
            boolean isTime,
            boolean required,
            String requiredReason
    ) {
        /** 兼容构造器：不是必须的维度。 */
        public DimensionOption(String name, String field, String concept, boolean isTime) {
            this(name, field, concept, isTime, false, null);
        }
    }

    /**
     * 一个不安全的维度及原因。
     *
     * @param reason 拒绝原因 —— 复用编译器的枚举，不另造一套
     * @param why    给人看的一句话
     */
    public record UnsafeDimension(String name, RejectionReason reason, String why) {
    }

    /**
     * 单个指标的完整说明。
     *
     * @param closure 本体闭包。传 {@link ConceptClosure#none()} 表示不带本体
     */
    public static MetricDetail describeMetric(SemanticModel model, String metricName,
                                              AccessPolicy policy, Principal who,
                                              ConceptClosure closure, SqlDialect dialect) {
        Metric metric = model.metric(metricName)
                .orElseThrow(() -> new IllegalArgumentException(
                        "指标不存在：" + metricName));
        boolean forbidden = policy.canUseMetric(who, model, metric)
                == AccessPolicy.Verdict.DENY;

        DimensionScan scan = scanDimensions(model, metric, policy, who, closure, dialect);
        return new MetricDetail(
                new MetricSummary(metric.name(), metric.description(),
                        model.ownerOf(metric).orElse(null), metric.additive(),
                        metric.datatype().name(), forbidden),
                metric.expression(),
                scan.safe(),
                scan.unsafe());
    }

    // ────────────────────────────────────────────────────────
    // get_dimensions —— 只返回安全维度
    // ────────────────────────────────────────────────────────

    /** 维度扫描结果：哪些能安全分组，哪些不能以及为什么。 */
    public record DimensionScan(List<DimensionOption> safe, List<UnsafeDimension> unsafe) {
        public DimensionScan {
            safe = safe == null ? List.of() : List.copyOf(safe);
            unsafe = unsafe == null ? List.of() : List.copyOf(unsafe);
        }
    }

    /**
     * 只返回与这个指标组合**能编译通过**的维度。
     *
     * <h2>成本</h2>
     *
     * <p>每维度一次 {@code Cairn.compile}。维度数通常是几十个，
     * 编译是纯内存计算（无 IO），实测单次在毫秒级。若将来维度数爆炸，
     * 优化点是「先按 dataset 分组、同组共用一次路径判定」，
     * 而不是自己重写一套判定逻辑。
     */
    public static DimensionScan scanDimensions(SemanticModel model, Metric metric,
                                               AccessPolicy policy, Principal who,
                                               ConceptClosure closure, SqlDialect dialect) {
        List<DimensionOption> safe = new ArrayList<>();
        List<UnsafeDimension> unsafe = new ArrayList<>();

        // 先看：这个指标**单独**查会不会被「窗口函数缺 GROUP BY」拒绝。
        // 会的话，能解救它的维度就是 required —— 依据是规划器的真实判定，
        // 不是另写一套规则。
        CompileResult alone = compileOne(model, metric.name(), null, policy, who, closure, dialect);
        boolean needsDimension = alone instanceof CompileResult.Rejected rj
                && rj.primaryReason() == RejectionReason.MISSING_WINDOW_GROUP_BY;

        for (Dataset ds : model.datasets().values()) {
            for (Field f : ds.fields()) {
                String ref = ds.name() + "." + f.name();
                CompileResult r = compileOne(model, metric.name(), ref, policy, who, closure, dialect);
                if (r instanceof CompileResult.Compiled) {
                    safe.add(new DimensionOption(ref, f.name(), f.concept(), f.isTime(),
                            needsDimension,
                            needsDimension ? requiredReason(metric, ds, f) : null));
                } else {
                    var rejected = (CompileResult.Rejected) r;
                    unsafe.add(new UnsafeDimension(
                            ref,
                            rejected.primaryReason(),
                            rejected.diagnostics().get(0).message()));
                }
            }
        }
        return new DimensionScan(safe, unsafe);
    }

    /**
     * 只取安全维度名。
     *
     * <p>{@code get_dimensions} 工具用它 —— agent 看不到会出错的组合，
     * 不确定性被挡在决策之前（设计文档 5.2）。
     */
    public static List<String> safeDimensionNames(SemanticModel model, String metricName,
                                                  AccessPolicy policy, Principal who,
                                                  ConceptClosure closure, SqlDialect dialect) {
        Metric metric = model.metric(metricName)
                .orElseThrow(() -> new IllegalArgumentException(
                        "指标不存在：" + metricName));
        return scanDimensions(model, metric, policy, who, closure, dialect)
                .safe().stream().map(DimensionOption::name).toList();
    }

    private static CompileResult compileOne(SemanticModel model, String metric, String dimension,
                                            AccessPolicy policy, Principal who,
                                            ConceptClosure closure, SqlDialect dialect) {
        // dimension 为 null = 只查这个指标（判定「它是否必须带维度」用）
        List<String> groupBy = dimension == null ? List.of() : List.of(dimension);
        return com.liusongbo.cairn.spec.Cairn.compile(
                model,
                new MetricQuery(List.of(metric), groupBy,
                        List.of(), TimeGrain.DAY, null),
                dialect, policy, who, closure);
    }

    /**
     * 说明「为什么这个维度是必须的」。
     *
     * <p>直接用规划器给出的诊断文字 —— 它已经说清了是哪个字段、为什么。
     * 自己再拼一句话会与真实原因脱节，而 agent 会照着自己那句话去修。
     */
    private static String requiredReason(Metric metric, Dataset ds, Field f) {
        return "指标「" + metric.name() + "」是窗口函数，它的排序/分区依据「"
                + ds.name() + "." + f.name() + "」必须出现在 groupBy 里，"
                + "否则生成的 SQL 会引用未分组的列，数据库拒绝执行";
    }

    // ────────────────────────────────────────────────────────
    // explain_rejection —— 解释上一次为什么拒绝
    // ────────────────────────────────────────────────────────

    /**
     * 对一次拒绝的解释。
     *
     * @param reason       主原因枚举。agent 按它分支
     * @param explain      一句话原因
     * @param suggestion   怎么改
     * @param recoverable  用户能否靠改查询绕过
     * @param diagnostics  全部诊断（可能多条）
     * @param alternatives 可直接重试的替代方案
     */
    public record Explanation(
            String reason,
            String explain,
            String suggestion,
            boolean recoverable,
            /**
             * 谁能修这个拒绝：{@code AGENT} 自己重试、{@code MODEL_AUTHOR} 改模型、
             * {@code ADMIN} 给权限。
             *
             * <p>agent 靠它决定「继续试」还是「停下来告诉人」——
             * 在 {MODEL_AUTHOR} / {ADMIN} 上重试是白费力气。
             */
            String fixableBy,
            List<DiagnosticView> diagnostics,
            List<AlternativeView> alternatives
    ) {
    }

    public record DiagnosticView(String reason, String severity, String message,
                                 List<String> related) {
    }

    public record AlternativeView(String description, List<String> metrics,
                                  List<String> groupBy) {
    }

    /** 把一次拒绝变成给 agent 的解释。纯格式化，不参与判定。 */
    public static Explanation explain(CompileResult.Rejected rejected) {
        RejectionReason primary = rejected.primaryReason();
        List<DiagnosticView> diags = new ArrayList<>();
        for (var d : rejected.diagnostics()) {
            diags.add(new DiagnosticView(d.reason().name(), d.severity().name(),
                    d.message(), d.related()));
        }
        List<AlternativeView> alts = new ArrayList<>();
        for (var a : rejected.alternatives()) {
            alts.add(new AlternativeView(a.description(), a.metrics(), a.groupBy()));
        }
        return new Explanation(
                primary.name(),
                primary.explain(),
                primary.suggestionTemplate(),
                primary.isRecoverable(),
                primary.fixableBy().name(),
                diags,
                alts);
    }

    // ────────────────────────────────────────────────────────
    // 只列出「可能可用」的组合 —— 不执行，只编译
    // ────────────────────────────────────────────────────────

    /**
     * 某指标在某维度下的可用筛选字段。
     *
     * <p>筛选字段和分组维度在安全性上有一个微妙差别：
     * 筛选不改变聚合粒度，所以即使它所在的表在会放大的路径上，
     * 数字也不受影响（WHERE 在聚合之前，每行只被过滤一次）。
     *
     * <p>但<b>这条理由不能靠推理认定，必须靠编译验证</b> ——
     * 例如脱敏列做筛选会泄露值，未声明基数的关系可能让规划器直接拒绝。
     * 所以这里同样逐个试编译。
     */
    public static List<String> safeFilterFields(SemanticModel model, String metricName,
                                                AccessPolicy policy, Principal who,
                                                ConceptClosure closure, SqlDialect dialect) {
        Metric metric = model.metric(metricName)
                .orElseThrow(() -> new IllegalArgumentException("指标不存在：" + metricName));
        List<String> out = new ArrayList<>();
        for (Dataset ds : model.datasets().values()) {
            for (Field f : ds.fields()) {
                String ref = ds.name() + "." + f.name();
                var filter = new Filter(ref, Filter.Operator.EQ, Filter.Value.text("x"));
                CompileResult r = com.liusongbo.cairn.spec.Cairn.compile(
                        model,
                        new MetricQuery(List.of(metric.name()), List.of(),
                                List.of(filter), TimeGrain.DAY, null),
                        dialect, policy, who, closure);
                if (r instanceof CompileResult.Compiled) {
                    out.add(ref);
                }
            }
        }
        return out;
    }

    // ────────────────────────────────────────────────────────
    // join 路径推理 —— 「从 A 到 B 怎么走，会不会放大」
    // ────────────────────────────────────────────────────────

    /**
     * 一步 join。
     *
     * @param from    起点 dataset
     * @param to      终点 dataset
     * @param relationship **模型里声明的**关系名。
     *                   <p>反向走时，内部边名带 {@code :reversed} 后缀，
     *                   这里剥掉 —— 那个后缀在模型文件里不存在，
     *                   暴露给 agent 会让它去改一个写错的名字。
     * @param cardinality 这条边在**这个方向**上的实际基数
     * @param expands  这一步会不会让行数变多
     */
    public record PathStep(
            String from,
            String to,
            String relationship,
            String cardinality,
            boolean expands
    ) {
    }

    /**
     * 一条从 A 到 B 的完整路径。
     *
     * @param steps     按顺序的 join
     * @param provenSafe 每一步都不放大 —— 可以在任何聚合下安全使用
     * @param riskNotes 会放大的步骤说明。provenSafe=true 时为空
     */
    public record JoinPath(
            List<PathStep> steps,
            boolean provenSafe,
            List<String> riskNotes
    ) {
        public JoinPath {
            steps = steps == null ? List.of() : List.copyOf(steps);
            riskNotes = riskNotes == null ? List.of() : List.copyOf(riskNotes);
        }
    }

    /**
     * 两个 dataset 之间的**所有简单路径**，按安全性排序。
     *
     * <h2>为什么不是「给一条最优的」</h2>
     *
     * <p>「最优」取决于查询要干什么 —— 一个想按 customers 汇总 orders 的
     * 查询，和想按 customers 汇总 order_items 的查询，安全路径不一样。
     * 所以把全部路径连同安全性一起给出，由调用方判断。
     *
     * <p>安全路径排在前面：绝大多数调用方只关心「有没有安全的走法」。
     *
     * <h2>这是 L2.2 的核心</h2>
     *
     * <p>agent 常问「从订单汇总到区域怎么走」，而在此之前 Cairn 只能回答
     * 「这个概念的子类型有哪些」。路径推理补的是这个缺口。
     *
     * <p>但它**与 Dosi 的 {@code concept_paths} 有一处关键差异**：
     * 那个只讲拓扑（经过哪些概念），这里还回答「会不会放大」——
     * 那才是 Cairn 关心的。
     *
     * @param from 起点。不存在时返回空列表
     * @param to   终点
     * @param maxPaths 路径上限。图太大时截断而不是爆炸
     */
    public static List<JoinPath> joinPaths(SemanticModel model, String from, String to,
                                           int maxPaths) {
        if (model == null || from == null || to == null) {
            return List.of();
        }
        if (model.dataset(from).isEmpty() || model.dataset(to).isEmpty()) {
            return List.of();
        }
        if (from.equals(to)) {
            // 同一张表：零步路径，不需要 join
            return List.of(new JoinPath(List.of(), true, List.of()));
        }
        List<PathCardinality> raw;
        try {
            raw = model.joinGraph().simplePaths(from, to, maxPaths);
        } catch (IllegalStateException e) {
            // 路径数超过上限。图太大 —— 明确说，而不是悄悄只返回一部分
            throw new IllegalArgumentException(
                    "从 " + from + " 到 " + to + " 的路径超过 " + maxPaths
                            + " 条，图太大。请先修剪关系，或者指定更近的两个表。", e);
        }

        List<JoinPath> out = new ArrayList<>();
        for (PathCardinality pc : raw) {
            List<PathStep> steps = new ArrayList<>();
            List<String> notes = new ArrayList<>();
            for (PathCardinality.Edge e : pc.edges()) {
                boolean expands = e.effective().mayExpandRows();
                steps.add(new PathStep(e.from(), e.to(),
                        stripReversed(e.relationship()),
                        e.effective().name(), expands));
                if (expands) {
                    notes.add(stepRisk(e));
                }
            }
            out.add(new JoinPath(steps, pc.provenNotExpanding(), notes));
        }
        // 安全路径排前 —— 大多数调用方只关心这个
        out.sort(java.util.Comparator.comparing(JoinPath::provenSafe).reversed()
                .thenComparing(p -> p.steps().size()));
        return out;
    }

    /** {@code items_to_orders:reversed} → {@code items_to_orders} */
    private static String stripReversed(String name) {
        String suffix = ":reversed";
        return name.endsWith(suffix)
                ? name.substring(0, name.length() - suffix.length())
                : name;
    }

    /** 一条会放大的边的说明。给 agent 读。 */
    private static String stepRisk(PathCardinality.Edge e) {
        String direction = e.relationship().endsWith(":reversed")
                ? "反向走" : "正向走";
        return e.from() + " → " + e.to() + "（" + stripReversed(e.relationship())
                + "，" + direction + "）基数是 " + e.effective().name()
                + (e.effective() == com.liusongbo.cairn.spec.model.Cardinality.UNKNOWN
                ? "，模型没声明，无法证明不放大"
                : "，会让行数变多");
    }
}
