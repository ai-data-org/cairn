package com.liusongbo.cairn.spec.tool;

import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.Field;
import com.liusongbo.cairn.spec.model.SemanticModel;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 跨模型血缘：模型之间靠什么连起来。
 *
 * <h2>单模型血缘答不了的问题</h2>
 *
 * <p>{@link Lineage} 只看一个模型内部：这个指标读哪些列。
 * 但企业里模型不止一个 —— 销售、财务、人事各自建模，
 * 它们之间有三条真实的连接线：
 *
 * <ul>
 *   <li><b>共享物理表</b>：两个模型都读 {@code dw.orders}。
 *       改这张表的列会同时影响两个模型</li>
 *   <li><b>共享概念</b>：两个模型都有字段挂在概念 {@code Region} 上。
 *       本体改这个概念，两个模型的行为一起变</li>
 *   <li><b>共享字段名</b>：都叫 {@code orders.amount}。
 *       <b>这条最弱</b> —— 同名不代表同一列，可能是巧合</li>
 * </ul>
 *
 * <h2>为什么共享字段名单独列、且标为弱信号</h2>
 *
 * <p>物理表与概念是**可证明的同一性**：表名相同就是同一张表，
 * 概念相同就是同一个业务词。
 *
 * <p>但字段名相同只是**巧合的可能**。两个团队各自建了
 * {@code orders.amount}，一个指订单总额、一个指含税总额 ——
 * 把它们当成同一条血缘会误导人去做无谓的联动回归。
 *
 * <p>所以它单独一个类别，界面上也要单独显示。
 * 宁可少报，不要假报 —— 与 {@link Lineage} 的取向一致。
 *
 * <h2>它不判断对错</h2>
 *
 * <p>两个模型共享一张表不是错误，是事实。这里只报告事实，
 * 由人决定「要不要把它们合成一个模型」或者「改表时要通知谁」。
 */
public final class CrossModelLineage {

    private CrossModelLineage() {
    }

    // ────────────────────────────────────────────────────────
    // 类型
    // ────────────────────────────────────────────────────────

    /** 两个模型之间的一条连接。 */
    public enum LinkKind {
        /** 读同一张物理表 —— 可证明 */
        PHYSICAL_TABLE,
        /** 字段挂在同一个本体概念上 —— 可证明 */
        CONCEPT,
        /** 只是字段名相同 —— **弱信号**，可能只是巧合 */
        FIELD_NAME
    }

    /**
     * 一条跨模型连接。
     *
     * @param kind     连接类型
     * @param key      连接点的名字（物理表全名 / 概念名 / 字段名）
     * @param aModel   模型 A
     * @param aRefs    A 里用到这个连接点的位置（dataset.field，物理表类为空）
     * @param bModel   模型 B
     * @param bRefs    B 里用到这个连接点的位置
     */
    public record Link(
            LinkKind kind,
            String key,
            String aModel,
            List<String> aRefs,
            String bModel,
            List<String> bRefs
    ) {
        public Link {
            aRefs = aRefs == null ? List.of() : List.copyOf(aRefs);
            bRefs = bRefs == null ? List.of() : List.copyOf(bRefs);
        }

        /** 弱信号：同名但无法证明是同一列。界面据此降低它的视觉权重。 */
        public boolean weak() {
            return kind == LinkKind.FIELD_NAME;
        }
    }

    /**
     * 跨模型血缘的完整结果。
     *
     * @param models 参与分析的模型名（只含已发布）
     * @param links  所有连接，按「强 → 弱、连接点 → 模型名」排序
     */
    public record Report(List<String> models, List<Link> links) {
        public Report {
            models = models == null ? List.of() : List.copyOf(models);
            links = links == null ? List.of() : List.copyOf(links);
        }

        /** 两个模型之间有没有任何连接（强或弱）。 */
        public boolean connects(String a, String b) {
            return links.stream().anyMatch(l ->
                    (l.aModel().equals(a) && l.bModel().equals(b))
                    || (l.aModel().equals(b) && l.bModel().equals(a)));
        }

        /** 只留强信号（物理表 + 概念）。 */
        public List<Link> strongLinks() {
            return links.stream().filter(l -> !l.weak()).toList();
        }
    }

    // ────────────────────────────────────────────────────────
    // 计算
    // ────────────────────────────────────────────────────────

    /**
     * 算出模型之间所有的连接。
     *
     * <p>模型名 → 模型。**只传已发布的** —— 草稿还没生效，
     * 把它算进来会让人以为改草稿会波及别的模型。
     */
    public static Report analyze(Map<String, SemanticModel> models) {
        if (models == null || models.isEmpty()) {
            return new Report(List.of(), List.of());
        }
        // 名字排序，保证输出稳定 —— 否则每次刷新链接顺序都变
        List<String> names = new ArrayList<>(new TreeMap<>(models).keySet());
        List<Link> links = new ArrayList<>();

        links.addAll(byPhysicalTable(models, names));
        links.addAll(byConcept(models, names));
        links.addAll(byFieldName(models, names));

        // 去掉「已被强信号覆盖」的同名噪音。
        //
        // finance 与 retail 都读 cairn_retail.orders，那么 orders.amount 的
        // 同名字段连接就是**冗余的**：那两列是同一列，已经被物理表连接
        // 说清楚了。再列一遍弱信号只会让人以为还有一条独立的依赖。
        //
        // 只有「两个模型之间没有任何强连接」时，同名字段才是唯一线索，
        // 那时它值得报出来。
        java.util.Set<String> strongPairs = new java.util.HashSet<>();
        for (Link l : links) {
            if (!l.weak()) {
                strongPairs.add(pairKey(l.aModel(), l.bModel()));
            }
        }
        links.removeIf(l -> l.weak() && strongPairs.contains(pairKey(l.aModel(), l.bModel())));

        // 强信号在前，同强度按连接点、再按模型名
        links.sort(Comparator
                .comparing((Link l) -> l.weak())
                .thenComparing(Link::key)
                .thenComparing(Link::aModel)
                .thenComparing(Link::bModel));

        return new Report(names, links);
    }

    /** 读同一张物理表。 */
    private static List<Link> byPhysicalTable(Map<String, SemanticModel> models,
                                              List<String> names) {
        // 物理表 → 模型 → 用到它的 dataset
        Map<String, Map<String, Set<String>>> index = new TreeMap<>();
        for (String name : names) {
            for (Dataset ds : models.get(name).datasets().values()) {
                index.computeIfAbsent(ds.source(), k -> new TreeMap<>())
                        .computeIfAbsent(name, k -> new LinkedHashSet<>())
                        .add(ds.name());
            }
        }
        return pairs(index, LinkKind.PHYSICAL_TABLE);
    }

    /** 字段挂在同一个概念上。 */
    private static List<Link> byConcept(Map<String, SemanticModel> models,
                                        List<String> names) {
        Map<String, Map<String, Set<String>>> index = new TreeMap<>();
        for (String name : names) {
            for (Dataset ds : models.get(name).datasets().values()) {
                for (Field f : ds.fields()) {
                    if (!f.hasConcept()) {
                        continue;
                    }
                    index.computeIfAbsent(f.concept(), k -> new TreeMap<>())
                            .computeIfAbsent(name, k -> new LinkedHashSet<>())
                            .add(ds.name() + "." + f.name());
                }
            }
        }
        return pairs(index, LinkKind.CONCEPT);
    }

    /**
     * 字段名相同。
     *
     * <p>这里**只比字段名，不比 dataset 名** —— 两个模型可能一个叫
     * {@code orders}、一个叫 {@code fact_orders}，但都读 {@code dw.orders}
     * 的 {@code amount} 列。那属于物理表类，不在这里重复报。
     *
     * <p>为了让「同名」这个信号尽量有意义，要求字段名带 dataset 前缀一起比：
     * {@code orders.amount} 与 {@code orders.amount} 才算同名。
     * 裸比 {@code amount} 会把所有叫 amount 的列都连起来，噪音太大。
     */
    private static List<Link> byFieldName(Map<String, SemanticModel> models,
                                          List<String> names) {
        Map<String, Map<String, Set<String>>> index = new TreeMap<>();
        for (String name : names) {
            for (Dataset ds : models.get(name).datasets().values()) {
                for (Field f : ds.fields()) {
                    String ref = ds.name() + "." + f.name();
                    index.computeIfAbsent(ref, k -> new TreeMap<>())
                            .computeIfAbsent(name, k -> new LinkedHashSet<>())
                            .add(ref);
                }
            }
        }
        return pairs(index, LinkKind.FIELD_NAME);
    }

    /**
     * 把一个「连接点 → 模型 → 引用位置」的索引摊成两两配对的 Link。
     *
     * <p>N 个模型共享同一个连接点时，产生 C(N,2) 条边。N 通常是个位数，
     * 直接两两配对即可。
     */
    /**
     * 无序模型对的键。{@code (a,b)} 与 {@code (b,a)} 得到同一个值。
     */
    private static String pairKey(String a, String b) {
        return a.compareTo(b) <= 0 ? a + "\u0000" + b : b + "\u0000" + a;
    }

    private static List<Link> pairs(Map<String, Map<String, Set<String>>> index,
                                    LinkKind kind) {
        List<Link> out = new ArrayList<>();
        index.forEach((key, byModel) -> {
            List<String> ms = new ArrayList<>(byModel.keySet());
            for (int i = 0; i < ms.size(); i++) {
                for (int j = i + 1; j < ms.size(); j++) {
                    String a = ms.get(i);
                    String b = ms.get(j);
                    out.add(new Link(kind, key,
                            a, List.copyOf(byModel.get(a)),
                            b, List.copyOf(byModel.get(b))));
                }
            }
        });
        return out;
    }

    // ────────────────────────────────────────────────────────
    // 供界面画图用
    // ────────────────────────────────────────────────────────

    /**
     * 跨模型图：模型是节点，连接是边。
     *
     * <h2>为什么这里可以画全图，单模型那边不行</h2>
     *
     * <p>单模型的图有几十个字段节点，画出来查不了（见 ADR-0023）。
     * 但跨模型的图**节点就是模型数** —— 企业里通常是个位数到十几个。
     * 这个规模正好是图能发挥作用的区间：一眼看出哪几个模型耦合最紧。
     *
     * @param nodes 模型节点。id 是 {@code model:<name>}
     * @param edges 连接边。同两个模型之间的多条连接合并成一条，
     *              {@code weight} 是连接数，{@code kinds} 是涉及的类别
     */
    public record Graph(List<Node> nodes, List<Edge> edges) {
        public Graph {
            nodes = nodes == null ? List.of() : List.copyOf(nodes);
            edges = edges == null ? List.of() : List.copyOf(edges);
        }
    }

    /** 一个模型节点。{@code linkCount} 是它参与了多少条连接。 */
    public record Node(String id, String name, int linkCount) {
    }

    /**
     * 两个模型之间的一条边。
     *
     * @param weight 这两个模型之间的连接条数（同一张表 + 同一个概念…）
     * @param kinds  涉及的连接类别
     * @param strong 有没有强信号连接（物理表或概念）
     */
    public record Edge(String from, String to, int weight, List<LinkKind> kinds,
                       boolean strong) {
        public Edge {
            kinds = kinds == null ? List.of() : List.copyOf(kinds);
        }
    }

    public static Graph graph(Report report) {
        if (report == null) {
            return new Graph(List.of(), List.of());
        }
        // 每个模型参与多少条连接
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String m : report.models()) {
            counts.put(m, 0);
        }
        // 无序对 (a,b) → 聚合
        Map<String, List<Link>> byPair = new LinkedHashMap<>();
        for (Link l : report.links()) {
            counts.merge(l.aModel(), 1, Integer::sum);
            counts.merge(l.bModel(), 1, Integer::sum);
            String key = l.aModel().compareTo(l.bModel()) <= 0
                    ? l.aModel() + "\u0000" + l.bModel()
                    : l.bModel() + "\u0000" + l.aModel();
            byPair.computeIfAbsent(key, k -> new ArrayList<>()).add(l);
        }

        List<Node> nodes = new ArrayList<>();
        for (var e : counts.entrySet()) {
            nodes.add(new Node("model:" + e.getKey(), e.getKey(), e.getValue()));
        }

        List<Edge> edges = new ArrayList<>();
        for (var e : byPair.entrySet()) {
            String[] parts = e.getKey().split("\u0000");
            List<Link> ls = e.getValue();
            Set<LinkKind> kinds = new LinkedHashSet<>();
            boolean strong = false;
            for (Link l : ls) {
                kinds.add(l.kind());
                strong |= !l.weak();
            }
            edges.add(new Edge("model:" + parts[0], "model:" + parts[1], ls.size(),
                    List.copyOf(kinds), strong));
        }
        // 边按强度降序 —— 画图时粗线先画，不会被细线盖住
        edges.sort(Comparator.comparing(Edge::strong).reversed()
                .thenComparing(Comparator.comparingInt(Edge::weight).reversed())
                .thenComparing(Edge::from));
        return new Graph(nodes, edges);
    }
}
