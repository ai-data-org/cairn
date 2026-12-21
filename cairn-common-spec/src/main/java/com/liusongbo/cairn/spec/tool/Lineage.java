package com.liusongbo.cairn.spec.tool;

import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.ExpressionInspector;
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
 * 指标血缘：一个指标从哪来，改一个字段会影响谁。
 *
 * <h2>两个方向都要</h2>
 *
 * <p>正向（{@code lineageOf}）：这个指标读了哪些表、哪些列。
 * 「这个数字是怎么算出来的」。
 *
 * <p>反向（{@code impactOf}）：改这个字段/这张表，会让哪些指标变。
 * 「改了这里要回归什么」。
 *
 * <h2>为什么反向是 Cairn 的差异</h2>
 *
 * <p>Datus 的 {@code lineage_graph} 是正向 DAG（物理表 → dataset →
 * 原子指标 → 派生指标）。但人问血缘最常见的方式是反的：
 * <b>「我要改 orders.amount，会影响哪些指标」</b>。
 *
 * <p>正向图答不了这个 —— 得把整张图倒过来找。这里直接提供反向查询。
 *
 * <h2>准确性靠什么</h2>
 *
 * <p>列级依赖从**指标表达式**里提取（{@link ExpressionInspector#referencedFields}）。
 * 那是文本解析，不是 SQL 语法树 —— 有误判可能。
 *
 * <p>但这里只用于**展示血缘**，不参与编译判定。多一条边是噪音，
 * 少一条边才是危险。所以匹配偏保守：只认模型里真实存在的字段名。
 *
 * <h2>与影响面分析（ADR-0011）的关系</h2>
 *
 * <p>影响面分析是「发布新版本 → 回放历史查询 → 看哪些会失败」。
 * 那是**运行时**的、基于真实查询的。
 *
 * <p>血缘是**静态**的：不跑查询，只看模型本身说谁依赖谁。
 * 两者互补：血缘先告诉你「理论上会影响哪些指标」，影响面再告诉你
 * 「实际有多少查询会受影响」。
 */
public final class Lineage {

    private Lineage() {
    }

    // ────────────────────────────────────────────────────────
    // 类型
    // ────────────────────────────────────────────────────────

    /** 血缘节点的类别。四层，与 Dosi 的分层一致。 */
    public enum Layer {
        /** 物理表 */
        PHYSICAL,
        /** 语义 dataset */
        DATASET,
        /** 字段 / 列 */
        FIELD,
        /** 指标 */
        METRIC
    }

    /**
     * 一个节点。
     *
     * @param id    唯一标识。物理层是 source 全名，其余是「dataset.name」或指标名
     * @param layer 属于哪一层
     * @param label 给人看的名字
     */
    public record Node(String id, Layer layer, String label) {
    }

    /** 边的种类。 */
    public enum EdgeKind {
        /** 物理表 → dataset */
        SOURCED_FROM,
        /** 字段 → dataset（归属） */
        BELONGS_TO,
        /** 指标 → 它读的字段 */
        READS,
        /** 指标 → 它聚合的 dataset */
        AGGREGATES_OVER
    }

    /** 一条边。 */
    public record Edge(String from, String to, EdgeKind kind) {
    }

    /**
     * 血缘里的一个列，带上展示需要的信息。
     *
     * <p>{@link Trace#fields()} 只给名字（{@code orders.amount}），
     * 对人来说不够 —— 看到「amount」还得回模型里翻它是什么类型、
     * 什么意思。这里把那些一并带出来，免得界面自己再查一遍模型。
     *
     * @param dataset    所属 dataset
     * @param field      字段名
     * @param expression 字段表达式（通常就是物理列名）
     * @param datatype   逻辑类型
     * @param description 业务含义，可能为 null
     * @param concept    概念归属，可能为 null
     */
    public record Column(
            String dataset,
            String field,
            String expression,
            String datatype,
            String description,
            String concept
    ) {
    }

    /**
     * 一个指标的血缘。
     *
     * @param metric     指标名
     * @param datasets   它读了哪些 dataset
     * @param fields     它读了哪些字段（dataset.field）
     * @param physical   这些 dataset 对应哪些物理表
     * @param derived    它依赖的其它指标（目前恒为空 —— 见类注释的「已知限制」）
     * @param columns    与 {@code fields} 同序的详细列信息，供界面展示
     */
    public record Trace(
            String metric,
            List<String> datasets,
            List<String> fields,
            List<String> physical,
            List<String> derived,
            List<Column> columns
    ) {
        public Trace {
            datasets = datasets == null ? List.of() : List.copyOf(datasets);
            fields = fields == null ? List.of() : List.copyOf(fields);
            physical = physical == null ? List.of() : List.copyOf(physical);
            derived = derived == null ? List.of() : List.copyOf(derived);
            columns = columns == null ? List.of() : List.copyOf(columns);
        }

        /** 兼容构造器：只要名字不要详情。 */
        public Trace(String metric, List<String> datasets, List<String> fields,
                     List<String> physical, List<String> derived) {
            this(metric, datasets, fields, physical, derived, List.of());
        }
    }

    // ────────────────────────────────────────────────────────
    // 正向：指标 → 它依赖什么
    // ────────────────────────────────────────────────────────

    /**
     * 一个指标读了哪些表、哪些列。
     *
     * @throws IllegalArgumentException 指标不存在
     */
    public static Trace lineageOf(SemanticModel model, String metricName) {
        Metric m = model.metric(metricName)
                .orElseThrow(() -> new IllegalArgumentException("指标不存在：" + metricName));

        Set<String> datasets = new LinkedHashSet<>();
        Set<String> fields = new LinkedHashSet<>();
        Set<String> physical = new LinkedHashSet<>();
        List<Column> columns = new ArrayList<>();

        // dataset-scoped：owner 就是它读的表
        if (m.isDatasetScoped()) {
            datasets.add(m.owner());
        } else {
            // model-scoped：从表达式里认 dataset 前缀
            datasets.addAll(ExpressionInspector.referencedDatasets(
                    m.expression(), model.datasets().keySet()));
        }

        for (String dsName : datasets) {
            Dataset ds = model.dataset(dsName).orElse(null);
            if (ds == null) {
                continue;
            }
            physical.add(ds.source());
            Set<String> known = fieldNames(ds);
            Set<String> used = ExpressionInspector.referencedFields(
                    m.expression(), ds.name(), known);
            for (String f : used) {
                fields.add(ds.name() + "." + f);
                Field fd = ds.field(f);
                // fd 理论上不会为 null —— referencedFields 只返回模型里真实存在的名字。
                // 但血缘不该因为一个假设而崩，缺就少一行详情。
                if (fd != null) {
                    columns.add(new Column(ds.name(), fd.name(), fd.expression(),
                            fd.datatype().name(), fd.description(), fd.concept()));
                }
            }
        }
        return new Trace(m.name(), List.copyOf(datasets), List.copyOf(fields),
                List.copyOf(physical), List.of(), List.copyOf(columns));
    }

    // ────────────────────────────────────────────────────────
    // 反向：改了这个 → 谁受影响
    // ────────────────────────────────────────────────────────

    /**
     * 改一个字段，会影响哪些指标。
     *
     * <p>这是血缘最常见的问法：「我要改 orders.amount，要回归哪些指标」。
     *
     * <h2>为什么还要返回 relationships</h2>
     *
     * <p>列级血缘只追踪**指标表达式**里的引用。但有些字段只出现在
     * 关系定义里（join 键，比如 {@code orders.customer_id}）——
     * 它们不影响任何指标的表达式，却影响 join 能不能成立。
     *
     * <p>实测：改 {@code orders.customer_id} 时指标列表是空的。
     * 如果只说「没有影响」，用户会以为血缘漏了这个字段，
     * 而实际上它影响了关系。
     *
     * <p>所以把「用在哪些关系里」一起返回。
     *
     * @param fieldRef {@code dataset.field} 或唯一时只写 {@code field}
     */
    public record FieldImpact(
            String field,
            List<String> metrics,
            List<String> relationships
    ) {
        public FieldImpact {
            metrics = metrics == null ? List.of() : List.copyOf(metrics);
            relationships = relationships == null ? List.of() : List.copyOf(relationships);
        }

        /** 真的什么都不影响。 */
        public boolean noImpact() {
            return metrics.isEmpty() && relationships.isEmpty();
        }
    }

    public static FieldImpact impactOfField(SemanticModel model, String fieldRef) {
        if (model == null || fieldRef == null || fieldRef.isBlank()) {
            return new FieldImpact(fieldRef, List.of(), List.of());
        }
        var lookup = model.lookupField(fieldRef);
        if (!(lookup instanceof SemanticModel.FieldLookup.Found found)) {
            return new FieldImpact(fieldRef, List.of(), List.of());
        }
        String dataset = found.dataset();
        String field = found.field().name();

        List<String> metrics = new ArrayList<>();
        for (Metric m : model.metrics().values()) {
            if (readsField(model, m, dataset, field)) {
                metrics.add(m.name());
            }
        }

        // 这个字段用在哪些关系里（作为任一端的连接列）
        List<String> rels = new ArrayList<>();
        for (Dataset ds : model.datasets().values()) {
            for (var e : model.joinGraph().edgesFrom(ds.name())) {
                var r = e.relationship();
                boolean hit = (r.from().equals(dataset)
                        && r.fromFields().contains(field))
                        || (r.to().equals(dataset) && r.toFields().contains(field));
                if (hit) {
                    // 正反两个方向指向同一条关系：名字带 :reversed 后缀。
                    // 剥掉再去重，否则同一个关系会出现两次。
                    String name = r.name().endsWith(":reversed")
                            ? r.name().substring(0, r.name().length() - ":reversed".length())
                            : r.name();
                    if (!rels.contains(name)) {
                        rels.add(name);
                    }
                }
            }
        }
        return new FieldImpact(dataset + "." + field, metrics, rels);
    }

    /**
     * 改一张表（或它的某个字段），会影响哪些指标。
     *
     * @param datasetName dataset 名
     * @param fieldName   字段名。为 null 时表示「整张表」
     */
    public static List<String> impactOfDataset(SemanticModel model, String datasetName,
                                               String fieldName) {
        if (model == null || datasetName == null) {
            return List.of();
        }
        Dataset ds = model.dataset(datasetName).orElse(null);
        if (ds == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Metric m : model.metrics().values()) {
            if (fieldName == null) {
                // 整张表：只要这个指标读它就算
                if (readsDataset(model, m, datasetName)) {
                    out.add(m.name());
                }
            } else if (readsField(model, m, datasetName, fieldName)) {
                out.add(m.name());
            }
        }
        return out;
    }

    private static boolean readsDataset(SemanticModel model, Metric m, String dataset) {
        if (m.isDatasetScoped()) {
            return dataset.equals(m.owner());
        }
        return ExpressionInspector.referencedDatasets(
                m.expression(), model.datasets().keySet()).contains(dataset);
    }

    private static boolean readsField(SemanticModel model, Metric m, String dataset, String field) {
        if (!readsDataset(model, m, dataset)) {
            return false;
        }
        Dataset ds = model.dataset(dataset).orElse(null);
        if (ds == null) {
            return false;
        }
        return ExpressionInspector.referencedFields(
                m.expression(), dataset, fieldNames(ds)).contains(field);
    }

    private static Set<String> fieldNames(Dataset ds) {
        Set<String> out = new LinkedHashSet<>();
        for (Field f : ds.fields()) {
            out.add(f.name());
        }
        return out;
    }

    // ────────────────────────────────────────────────────────
    // 完整的图（供 UI / agent 一次拿全）
    // ────────────────────────────────────────────────────────

    /** 整张血缘图。四层节点 + 边。 */
    public record Graph(List<Node> nodes, List<Edge> edges) {
        public Graph {
            nodes = nodes == null ? List.of() : List.copyOf(nodes);
            edges = edges == null ? List.of() : List.copyOf(edges);
        }
    }

    /**
     * 整个模型的血缘图。
     *
     * <p>大模型上节点会很多（每张表的每个字段都是一个节点）。
     * agent 一般不需要全图 —— 它要的是 {@link #lineageOf} 或
     * {@link #impactOfField}。这个方法是给 UI 画图用的。
     */
    public static Graph graph(SemanticModel model) {
        Map<String, Node> nodes = new LinkedHashMap<>();
        List<Edge> edges = new ArrayList<>();

        for (Dataset ds : model.datasets().values()) {
            String dsId = "dataset:" + ds.name();
            nodes.put(dsId, new Node(dsId, Layer.DATASET, ds.name()));

            String physId = "table:" + ds.source();
            nodes.putIfAbsent(physId, new Node(physId, Layer.PHYSICAL, ds.source()));
            edges.add(new Edge(physId, dsId, EdgeKind.SOURCED_FROM));

            for (Field f : ds.fields()) {
                String fId = "field:" + ds.name() + "." + f.name();
                nodes.put(fId, new Node(fId, Layer.FIELD, ds.name() + "." + f.name()));
                edges.add(new Edge(fId, dsId, EdgeKind.BELONGS_TO));
            }
        }

        for (Metric m : model.metrics().values()) {
            String mId = "metric:" + m.name();
            nodes.put(mId, new Node(mId, Layer.METRIC, m.name()));

            Set<String> dsNames = m.isDatasetScoped()
                    ? Set.of(m.owner())
                    : ExpressionInspector.referencedDatasets(
                            m.expression(), model.datasets().keySet());
            for (String dsName : dsNames) {
                Dataset ds = model.dataset(dsName).orElse(null);
                if (ds == null) {
                    continue;
                }
                edges.add(new Edge(mId, "dataset:" + dsName, EdgeKind.AGGREGATES_OVER));
                for (String f : ExpressionInspector.referencedFields(
                        m.expression(), dsName, fieldNames(ds))) {
                    edges.add(new Edge(mId, "field:" + dsName + "." + f, EdgeKind.READS));
                }
            }
        }
        return new Graph(List.copyOf(nodes.values()), edges);
    }
}
