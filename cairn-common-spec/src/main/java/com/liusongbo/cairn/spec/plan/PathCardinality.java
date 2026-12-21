package com.liusongbo.cairn.spec.plan;

import com.liusongbo.cairn.spec.model.Cardinality;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 一条 join 路径上的基数累积 —— 判定 fan trap 的全部数学。
 *
 * <h2>判定规则只有一条</h2>
 *
 * <p>把路径上每条边的「行数变化」相乘。若结果是「放大」，
 * 那么**来自路径起点这一侧的 measure，在聚合之后都会被重复累加**。
 *
 * <p>但「放大」本身不是结论。结论取决于<b>聚合的字段属于哪一侧</b>：
 *
 * <ul>
 *   <li>聚合的 measure 属于被展开的一侧（路径的「一」端）→ <b>安全</b>
 *       （例如按订单汇总明细数量：明细展开成 N 行，每行 qty 加起来是对的）</li>
 *   <li>聚合的 measure 属于会被复制的一侧（路径的「多」端）→ <b>fan trap</b></li>
 * </ul>
 *
 * <p>所以这个类只负责回答「这条路会不会放大」，是否安全由调用方结合
 * measure 归属判断。把两件事分开，是因为前者是纯算术（可穷举测试），
 * 后者需要模型信息。
 *
 * <h2>为什么未声明基数一律视为危险</h2>
 *
 * <p>{@link Cardinality#UNKNOWN} 会让 {@link #mayExpand()} 返回 true。
 * 见 ADR-0001：证明不了就不给数字。
 */
public final class PathCardinality {

    private final List<Edge> edges;

    /**
     * 一条已经走过方向调整的边：从 {@code from} 走到 {@code to} 时的实际基数。
     *
     * @param relationship 这条边来自哪条关系。<b>必须带</b>：同一对 dataset 之间
     *                     可以有多条关系（按不同列连），只记端点无法确定 ON 条件
     */
    public record Edge(String from, String to, Cardinality effective, String relationship) {
        public Edge {
            if (effective == null) {
                throw new IllegalArgumentException("边的基数不能为空");
            }
            if (relationship == null || relationship.isBlank()) {
                throw new IllegalArgumentException("边缺少关系名");
            }
        }

        /** 兼容构造器：无名的边。用于「空路径」这类没有真实关系的场景。 */
        public Edge(String from, String to, Cardinality effective) {
            this(from, to, effective, "<unnamed>");
        }
    }

    private PathCardinality(List<Edge> edges) {
        this.edges = List.copyOf(edges);
    }

    public static PathCardinality of(List<Edge> edges) {
        return new PathCardinality(edges == null ? List.of() : edges);
    }

    /** 单条边的路径。 */
    public static PathCardinality single(String from, String to, Cardinality cardinality) {
        return new PathCardinality(List.of(new Edge(from, to, cardinality)));
    }

    /**
     * 接上另一条路径。两条路径首尾相接时可合并；否则抛异常。
     *
     * <p>不做「智能拼接」：路径不相接是规划器的 bug，应该在开发期暴露，
     * 而不是在这里猜一个合理的拼接方式。
     */
    public PathCardinality then(PathCardinality next) {
        if (next.edges.isEmpty()) {
            return this;
        }
        if (edges.isEmpty()) {
            return next;
        }
        String myTail = edges.get(edges.size() - 1).to();
        String itsHead = next.edges.get(0).from();
        if (!myTail.equals(itsHead)) {
            throw new IllegalArgumentException(
                    "路径不相接：" + myTail + " ≠ " + itsHead);
        }
        List<Edge> merged = new ArrayList<>(edges);
        merged.addAll(next.edges);
        return new PathCardinality(merged);
    }

    /**
     * 这条路径是否可能让行数变多。
     *
     * <p>任何一条边是一对多或未声明，即为 true。
     */
    public boolean mayExpand() {
        return edges.stream().anyMatch(e -> e.effective().mayExpandRows());
    }

    /**
     * 是否每一条边都可以证明不会放大行数。
     *
     * <p>这个方法是「安全」的严格定义：全部边都是 MANY_TO_ONE 或 ONE_TO_ONE。
     * 一个 {@code true} 可以放心地用于任何聚合。
     */
    public boolean provenNotExpanding() {
        return edges.stream().noneMatch(e -> e.effective().mayExpandRows());
    }

    /**
     * 会放大行数的那些边。用于在拒绝提示里精确指出问题所在。
     */
    public List<Edge> expandingEdges() {
        return edges.stream().filter(e -> e.effective().mayExpandRows()).toList();
    }

    /** 路径经过的 dataset，按顺序。 */
    public List<String> datasets() {
        Set<String> seen = new LinkedHashSet<>();
        for (Edge e : edges) {
            seen.add(e.from());
            seen.add(e.to());
        }
        return List.copyOf(seen);
    }

    public List<Edge> edges() {
        return edges;
    }

    public boolean isEmpty() {
        return edges.isEmpty();
    }
}
