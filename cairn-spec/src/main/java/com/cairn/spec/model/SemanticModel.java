package com.cairn.spec.model;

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
        this.joinGraph = JoinGraph.of(rels);

        Map<String, Integer> counts = new java.util.LinkedHashMap<>();
        for (Relationship r : rels) {
            counts.put(r.name(), r.fromFields().size());
        }
        this.joinColumnCounts = Map.copyOf(counts);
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
