package com.cairn.spec.ossie;

import com.cairn.spec.model.Cardinality;
import com.cairn.spec.model.Dataset;
import com.cairn.spec.model.SemanticModel;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 模型体检:找出「会让查询被拒」的配置缺失,并给出可执行的修复建议。
 *
 * <h2>它为什么存在</h2>
 *
 * <p>ADR-0003 决定「缺 cardinality 就拒绝编译」。这个决定对正确性是必要的,
 * 但对用户是痛苦的 —— 尤其是导入一份现成的 Ossie 文档时,你会发现
 * 官方示例一个 cardinality 都没写。
 *
 * <p>所以必须有一个工具,能在**运行查询之前**告诉你:你的模型缺什么、
 * 补上之后哪些查询就能跑了。<b>这是拒绝策略的对价。</b>
 *
 * <h2>它只建议,不修改</h2>
 *
 * <p>推断出来的基数可能错。错着写进文档,就是一次静默错误的源头。
 * 所以 {@link Finding#suggested()} 只是文本建议,不自动写入。
 */
public final class ModelLint {

    private ModelLint() {
    }

    /**
     * @param relationship 关系名
     * @param problem      问题描述
     * @param suggested    建议(可空)。刻意是文本而不是枚举:
     *                     建议需要解释理由,而理由因模型而异
     */
    public record Finding(
            String relationship,
            String problem,
            String suggested
    ) {}

    /**
     * 体检。返回全部发现,按严重程度排序(会让查询被拒的在前)。
     */
    public static List<Finding> check(SemanticModel model) {
        return check(model, null);
    }

    /**
     * 带概念闭包的体检。
     *
     * <p>多出来的那一类检查：**字段的概念归属是不是根概念**。
     *
     * <p>闭包展开的触发条件是「用户筛的值是这个字段概念闭包里的一个名字」。
     * 字段归属设成叶子概念（比如 SalesDept）时，它的闭包只有它自己 ——
     * 于是用户筛任何父概念（Dept / TechDept）都不会展开，SQL 里直接是
     * {@code region = 'Dept'}，返回零行。看起来像「数据没有」，
     * 实际是模型配错了。
     *
     * @param closure 生效的概念闭包。**null 表示没有本体**，这一类检查跳过。
     *
     *                <p>不能传 {@link com.cairn.spec.ir.ConceptClosure#none()} 代替：
     *                它对任何概念都返回 {@code {自己}}，大小恒为 1 —— 于是每个
     *                有归属的字段都会被报成「叶子概念」。没本体时「叶子」这个
     *                判断没有依据，必须整类跳过。
     */
    public static List<Finding> check(SemanticModel model,
                                      com.cairn.spec.ir.ConceptClosure closure) {
        List<Finding> findings = new ArrayList<>();

        // 字段的概念归属：应当挂在有子类型的祖先上，否则闭包展开永远不触发。
        // 没有本体时整类跳过 —— 见 closure 的 @param 说明。
        if (closure != null) {
            for (Dataset ds : model.datasets().values()) {
                for (var field : ds.fields()) {
                    if (!field.hasConcept()) {
                        continue;
                    }
                    String c = field.concept();
                    var cl = closure.closureOf(c);
                    // 闭包里没有自己 → 这个概念**在本体里根本不存在**。
                    // 这和「存在但没子类型」是两回事：前者要用户去建概念，
                    // 后者要用户改归属。混成一句话，用户会去改一个本来没错的字段。
                    if (!cl.contains(c)) {
                        findings.add(new Finding(
                                ds.name() + "." + field.name(),
                                "这个概念归属「" + c + "」在生效的本体里找不到。"
                                        + "按它筛选时不会展开，而且筛出来的结果不可信。",
                                "先在「本体」里定义 " + c + " 并发布；或者把这个字段"
                                        + "的归属改成本体里已有的概念。"));
                    } else if (cl.size() <= 1) {
                        findings.add(new Finding(
                                ds.name() + "." + field.name(),
                                "这个概念归属「" + c + "」没有子类型，所以按它筛选时不会展开。"
                                        + "字段通常应当归属到一个有子类型的父概念上。",
                                "如果本意是「筛父概念时自动含子类型」，把归属改成它的祖先；"
                                        + "如果它就该是叶子，忽略这条。"));
                    }
                }
            }
        }

        // 逐个关系检查基数。SemanticModel 已经把 UNKNOWN 保留下来了
        // (OssieLoader 没有替规范默认成 ManyToOne,见 ADR-0003)。
        for (var edge : allDeclaredEdges(model)) {
            if (edge.effective() == Cardinality.UNKNOWN) {
                // 反向边的名字带 :reversed 后缀，报给用户时剥掉 ——
                // 用户在 YAML 里写的是原名，让他去找一个带后缀的关系会找不到。
                String name = stripReversed(edge.relationship().name());
                findings.add(new Finding(
                        name,
                        "没有声明 cardinality。所有依赖这条关系的查询都会被拒绝 —— "
                                + "引擎无法证明 join 之后行数不会放大。",
                        suggestCardinality(model, edge.relationship())));
            }
        }

        return List.copyOf(findings);
    }

    /**
     * 收集模型里「作者真正声明过」的关系(不含 JoinGraph 自动生成的反向边)。
     *
     * <p>反向边是图遍历用的,不是用户写的,不能对它报「缺基数」——
     * 那会让同一个问题报两次。
     */
    private static List<com.cairn.spec.model.JoinGraph.Edge> allDeclaredEdges(SemanticModel model) {
        Set<String> seen = new LinkedHashSet<>();
        List<com.cairn.spec.model.JoinGraph.Edge> out = new ArrayList<>();
        // 从每个 dataset 出发收集,按关系名去重(正反两条边指向同一个 Relationship)
        for (String ds : model.datasets().keySet()) {
            for (var e : model.joinGraph().edgesFrom(ds)) {
                // 只要正向边。反向边的 relationship 是 reversed() 的副本，
                // 它的 from/to 是反的 —— 拿它去查 to 的主键会查错表。
                // （见 JoinGraph.of：反向边用 r.reversed() 构造，名字带 :reversed）
                if (e.relationship().name().endsWith(":reversed")) {
                    continue;
                }
                if (seen.add(e.relationship().name())) {
                    out.add(e);
                }
            }
        }
        return out;
    }

    /** 反向边的名字带 {@code :reversed} 后缀（见 JoinGraph.of），展示时剥掉。 */
    private static String stripReversed(String name) {
        String suffix = ":reversed";
        return name.endsWith(suffix) ? name.substring(0, name.length() - suffix.length()) : name;
    }

    /**
     * 基于主键推测基数。
     *
     * <p>唯一一个「确定性」的推断是:{@code to_columns} 覆盖了 {@code to} 的主键
     * → 每个 from 行最多匹配一个 to 行 → {@code ManyToOne}。
     * 其余情况不给建议,因为猜就是错的开始。
     */
    private static String suggestCardinality(SemanticModel model,
                                             com.cairn.spec.model.Relationship r) {
        Dataset to = model.dataset(r.to()).orElse(null);
        if (to == null) {
            return null;
        }
        List<String> pk = to.primaryKey();
        if (pk.isEmpty()) {
            return null;
        }
        if (new LinkedHashSet<>(r.toFields()).containsAll(pk)) {
            return "to_columns " + r.toFields() + " 覆盖了 " + to.name()
                    + " 的主键 " + pk + ",所以每个 from 行最多匹配一行。"
                    + "建议写 cardinality: ManyToOne";
        }
        return null;
    }
}
