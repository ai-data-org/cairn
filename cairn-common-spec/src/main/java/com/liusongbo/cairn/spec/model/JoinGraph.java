package com.liusongbo.cairn.spec.model;

import com.liusongbo.cairn.spec.plan.PathCardinality;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 关系图：dataset 为点，relationship 为带基数的有向边。
 *
 * <h2>维护两个方向</h2>
 *
 * <p>每条 {@link Relationship} 会同时加入正反两个方向：
 * 正向用声明的基数，反向用 {@link Cardinality#reversed()}。
 * 这样规划时不必在每次遍历里判断「我现在是从哪一侧走的」——
 * 那是错一次就静默错的逻辑，不该散落在遍历代码里。
 *
 * <h2>为什么不做「最短路径」</h2>
 *
 * <p>行数更少的路径不等于更正确的路径。一条更短但会放大的路，比一条更长
 * 但不放大的路危险得多。所以这里提供的是「所有简单路径」的枚举接口，
 * 由规划器按**正确性优先**的顺序挑选，而不是按长度。
 */
public final class JoinGraph {

    /** 图里的一条有向边。 */
    public record Edge(String from, String to, Relationship relationship, Cardinality effective) {
        public Edge {
            if (from == null || to == null || relationship == null || effective == null) {
                throw new IllegalArgumentException("边的端点、关系与基数都不能为空");
            }
        }
    }

    private final Map<String, List<Edge>> outgoing;

    private JoinGraph(Map<String, List<Edge>> outgoing) {
        this.outgoing = outgoing;
    }

    /**
     * 从关系列表构图。
     *
     * <p>同一对 dataset 之间可能有多条边（不同的连接字段），
     * 所以这里用 List 而不是单个 Edge。
     */
    public static JoinGraph of(List<Relationship> relationships) {
        Map<String, List<Edge>> out = new LinkedHashMap<>();
        for (Relationship r : relationships) {
            out.computeIfAbsent(r.from(), k -> new ArrayList<>())
                    .add(new Edge(r.from(), r.to(), r, r.cardinality()));
            // 反向边的名字加 :reversed 后缀，避免与正向同名导致去重时混淆
            out.computeIfAbsent(r.to(), k -> new ArrayList<>())
                    .add(new Edge(r.to(), r.from(), r.reversed(), r.cardinality().reversed()));
        }
        // 复制成不可变，防止调用方持有的 List 被改
        Map<String, List<Edge>> frozen = new LinkedHashMap<>();
        out.forEach((k, v) -> frozen.put(k, List.copyOf(v)));
        return new JoinGraph(Map.copyOf(frozen));
    }

    public List<Edge> edgesFrom(String dataset) {
        return outgoing.getOrDefault(dataset, List.of());
    }

    /**
     * 从 {@code start} 到 {@code target} 的所有简单路径（不重复经过节点）。
     *
     * <p>为什么不返回「最优」一条：最优的标准依赖 measure 归属，
     * 那是规划器（而非图）的知识。图只负责如实报告有哪些走法。
     *
     * <p>简单路径的数量在图不大时是可接受的；若将来图变大导致爆炸，
     * 应当在这里加深度上限并明确报错，<b>而不是悄悄只返回一条</b>。
     *
     * @throws IllegalStateException 路径数超过 {@code maxPaths}，
     *         提示调用方图太大需要先做剪枝
     */
    public List<PathCardinality> simplePaths(String start, String target, int maxPaths) {
        if (start.equals(target)) {
            return List.of(PathCardinality.of(List.of()));
        }
        List<PathCardinality> found = new ArrayList<>();
        dfs(start, target, new LinkedHashSet<>(List.of(start)), new ArrayList<>(), found, maxPaths);
        return List.copyOf(found);
    }

    private void dfs(String current, String target, Set<String> visited,
                     List<PathCardinality.Edge> trail, List<PathCardinality> found, int maxPaths) {
        if (found.size() >= maxPaths) {
            throw new IllegalStateException(
                    "从 " + current + " 到 " + target + " 的路径超过 " + maxPaths + " 条，图太大");
        }
        for (Edge e : edgesFrom(current)) {
            if (e.to().equals(target)) {
                List<PathCardinality.Edge> path = new ArrayList<>(trail);
                path.add(new PathCardinality.Edge(
                        e.from(), e.to(), e.effective(), e.relationship().name()));
                found.add(PathCardinality.of(path));
                continue;
            }
            if (visited.contains(e.to())) {
                continue;
            }
            visited.add(e.to());
            trail.add(new PathCardinality.Edge(
                    e.from(), e.to(), e.effective(), e.relationship().name()));
            dfs(e.to(), target, visited, trail, found, maxPaths);
            trail.remove(trail.size() - 1);
            visited.remove(e.to());
        }
    }

    /** 从 {@code start} 能直接到达的 dataset。 */
    public Set<String> neighbors(String start) {
        Set<String> result = new LinkedHashSet<>();
        for (Edge e : edgesFrom(start)) {
            result.add(e.to());
        }
        return result;
    }

    /** 两个 dataset 之间是否存在至少一条路径。 */
    public boolean connected(String a, String b) {
        return !simplePaths(a, b, 200).isEmpty();
    }

    /**
     * 从一组 dataset 出发都能到达的那些 dataset 的闭包。
     * 用于判断「这几个 measure 所在的表能不能在同一个查询里相遇」。
     */
    public Optional<String> findCommonAncestor(Set<String> datasets) {
        if (datasets.isEmpty()) {
            return Optional.empty();
        }
        List<String> all = new ArrayList<>(datasets);
        String first = all.get(0);
        // 找第一个能从所有其它 dataset 到达的点
        Map<String, Integer> reachCount = new LinkedHashMap<>();
        for (String other : all) {
            if (other.equals(first)) {
                continue;
            }
            for (PathCardinality p : simplePaths(other, first, 200)) {
                // 只要连通即可，具体路径交给规划器
                reachCount.merge(first, 1, Integer::sum);
                break;
            }
        }
        return reachCount.containsKey(first) ? Optional.of(first) : Optional.empty();
    }
}
