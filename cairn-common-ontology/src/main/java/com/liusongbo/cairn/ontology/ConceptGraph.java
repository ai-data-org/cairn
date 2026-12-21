package com.liusongbo.cairn.ontology;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 概念的子类型图，以及它的传递闭包。
 *
 * <h2>闭包是什么</h2>
 *
 * <p>{@code RndDept extends TechDept extends Dept} 时：
 * <ul>
 *   <li>{@code closureOf("Dept")} = {Dept, TechDept, RndDept} —— 按父概念筛选要含子概念</li>
 *   <li>{@code closureOf("RndDept")} = {RndDept} —— 子概念不含父概念</li>
 * </ul>
 *
 * <p>方向很重要：**闭包是往下展开，不是往上**。用户说「看技术体系」，
 * 他要的是「所有属于技术体系的部门」，而不是「技术体系自己属于谁」。
 *
 * <h2>为什么构造时就检测环</h2>
 *
 * <p>{@code A extends B} 且 {@code B extends A} 时闭包仍然能算（都是 {A, B}），
 * 但那是**没有意义的模型** —— 两个概念互相是对方的父类型，说明作者写错了。
 *
 * <p>构造时拒绝，而不是运行时给一个「能算但没意义」的结果。
 * 这与 {@code SemanticModel} 的「构造即校验」一致。
 */
public final class ConceptGraph {

    private final Map<String, ConceptNode> nodes;

    /**
     * @param nodes 概念名 → 节点
     */
    private ConceptGraph(Map<String, ConceptNode> nodes) {
        this.nodes = Map.copyOf(nodes);
    }

    /** 一个概念节点：它的父概念与直接子概念。 */
    public record ConceptNode(
            String name,
            String type,
            List<String> parents,
            Set<String> children,
            List<String> requires
    ) {
        public ConceptNode {
            parents = parents == null ? List.of() : List.copyOf(parents);
            children = children == null ? Set.of() : Set.copyOf(children);
            requires = requires == null ? List.of() : List.copyOf(requires);
        }
    }

    /**
     * 从概念列表构图。
     *
     * @throws IllegalArgumentException 父概念不存在，或存在环
     */
    public static ConceptGraph of(List<OssieOntologyDocument.Concept> concepts) {
        Map<String, List<String>> parents = new LinkedHashMap<>();
        Map<String, String> types = new LinkedHashMap<>();
        Map<String, List<String>> requires = new LinkedHashMap<>();

        for (var c : concepts) {
            if (c.concept() == null || c.concept().isBlank()) {
                throw new IllegalArgumentException("概念缺 name");
            }
            if (parents.put(c.concept(), c.extends_()) != null) {
                throw new IllegalArgumentException("概念重名：" + c.concept());
            }
            types.put(c.concept(), c.type());
            requires.put(c.concept(), c.requires());
        }

        // 父概念必须存在。Ossie 的内置类型（String/Integer/...）不在文档里声明，
        // 它们由规范隐含提供 —— 见到它们时不当成「缺失」。
        for (var e : parents.entrySet()) {
            for (String p : e.getValue()) {
                if (!parents.containsKey(p) && !isBuiltIn(p)) {
                    throw new IllegalArgumentException(
                            "概念「" + e.getKey() + "」的父概念「" + p + "」不存在");
                }
            }
        }

        detectCycle(parents);

        // 建子索引
        Map<String, Set<String>> children = new LinkedHashMap<>();
        for (String name : parents.keySet()) {
            children.put(name, new LinkedHashSet<>());
        }
        for (var e : parents.entrySet()) {
            for (String p : e.getValue()) {
                children.computeIfAbsent(p, k -> new LinkedHashSet<>()).add(e.getKey());
            }
        }

        Map<String, ConceptNode> nodes = new LinkedHashMap<>();
        for (var e : parents.entrySet()) {
            String name = e.getKey();
            nodes.put(name, new ConceptNode(name, types.get(name), e.getValue(),
                    children.getOrDefault(name, Set.of()), requires.get(name)));
        }
        // 只作为父出现的概念（例如内置类型之外、文档里没声明的）也建节点
        for (var e : children.entrySet()) {
            nodes.computeIfAbsent(e.getKey(), k -> new ConceptNode(
                    k, "EntityType", List.of(), e.getValue(), List.of()));
        }

        return new ConceptGraph(nodes);
    }

    /**
     * 一个概念的传递闭包（含自身），**向下展开**。
     *
     * <p>BFS 而不是 DFS：BFS 保证结果按「距离」有序，
     * 而闭包用在 `IN (...)` 里时顺序不影响语义，但可读性好 ——
     * 「直接子类型在前」比「随便一个顺序」更容易看懂。
     */
    public Set<String> closureOf(String concept) {
        ConceptNode start = nodes.get(concept);
        if (start == null) {
            // 不认识的概念：返回它自己。调用方传入的是模型里的概念名，
            // 不认识说明模型没在本体里声明 —— 那不是错误，
            // 只是这个字段没有继承关系
            return Set.of(concept);
        }
        Set<String> out = new LinkedHashSet<>();
        List<String> queue = new ArrayList<>();
        out.add(concept);
        queue.add(concept);
        while (!queue.isEmpty()) {
            String current = queue.remove(0);
            ConceptNode node = nodes.get(current);
            if (node == null) {
                continue;
            }
            for (String child : node.children()) {
                if (out.add(child)) {
                    queue.add(child);
                }
            }
        }
        return out;
    }

    /** 一个概念的约束表达式。没声明时为空。 */
    public List<String> requiresOf(String concept) {
        ConceptNode n = nodes.get(concept);
        return n == null ? List.of() : n.requires();
    }

    /** 这个概念的**所有**约束，含从父概念继承的。 */
    public List<String> allRequiresOf(String concept) {
        List<String> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        collectRequires(concept, out, seen);
        return out;
    }

    private void collectRequires(String concept, List<String> out, Set<String> seen) {
        if (!seen.add(concept)) {
            return;
        }
        ConceptNode n = nodes.get(concept);
        if (n == null) {
            return;
        }
        out.addAll(n.requires());
        for (String p : n.parents()) {
            collectRequires(p, out, seen);
        }
    }

    public boolean has(String concept) {
        return nodes.containsKey(concept);
    }

    public ConceptNode node(String concept) {
        return nodes.get(concept);
    }

    public Set<String> allConcepts() {
        return nodes.keySet();
    }

    // ────────────────────────────────────────────────────────

    /**
     * 检测 extends 里的环。
     *
     * <p>用 DFS 的三色标记（白/灰/黑）：遇到灰色说明回到了当前路径上 —— 那就是环。
     *
     * <p>为什么必须检测：{@code A extends B} 且 {@code B extends A} 时闭包
     * 仍然「能算」（都是 {A,B}），但那是没有意义的模型。构造时拒绝，
     * 而不是运行时给一个能算但没意义的结果。
     */
    private static void detectCycle(Map<String, List<String>> parents) {
        Map<String, Integer> color = new LinkedHashMap<>();
        for (String name : parents.keySet()) {
            if (color.getOrDefault(name, 0) == 0) {
                dfsCycle(name, parents, color, new ArrayList<>());
            }
        }
    }

    private static void dfsCycle(String name, Map<String, List<String>> parents,
                                 Map<String, Integer> color, List<String> path) {
        color.put(name, 1); // 灰
        path.add(name);
        for (String p : parents.getOrDefault(name, List.of())) {
            if (isBuiltIn(p)) {
                continue;
            }
            int c = color.getOrDefault(p, 0);
            if (c == 1) {
                // 找到环：从 path 里 p 的位置截出来
                int idx = path.indexOf(p);
                List<String> cycle = idx >= 0
                        ? path.subList(idx, path.size())
                        : List.of(p, name);
                throw new IllegalArgumentException(
                        "概念继承存在环：" + String.join(" → ", cycle) + " → " + p
                                + "。这通常意味着 extends 写反了");
            }
            if (c == 0) {
                dfsCycle(p, parents, color, path);
            }
        }
        path.remove(path.size() - 1);
        color.put(name, 2); // 黑
    }

    /**
     * Ossie 的内置概念。
     *
     * <p>见 {@code ontology/ontology.md} 的 Built-in concepts：
     * 它们由规范隐含提供，不需要在文档里声明。见到时不当成「缺失的父概念」。
     */
    static boolean isBuiltIn(String name) {
        return switch (name) {
            case "Any", "Boolean", "Date", "DateTime", "Decimal",
                 "Float", "Integer", "String" -> true;
            default -> false;
        };
    }
}
