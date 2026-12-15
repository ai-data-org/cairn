package com.liusongbo.cairn.spec.ossie;

import com.liusongbo.cairn.spec.model.Cardinality;
import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.SemanticModel;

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
     * 一类问题的稳定标识。
     *
     * <p>为什么要有它,而 {@link #problem()} 不够:{@code problem} 是给人看的文案,
     * 会改写、会翻译、会因补充说明而变长。**健康度评分与问题分类不能建立在
     * 文案上** —— 改一句措辞就让分数变了,那种分数没人敢信。这里给每个
     * 类别一个不会变的代号。
     */
    public enum Code {
        /** 关系没写 cardinality。所有依赖它的查询都会被拒绝。 */
        MISSING_CARDINALITY,
        /** 字段挂在生效本体里不存在的概念上。筛父概念时**静默不展开**。 */
        UNKNOWN_CONCEPT,
        /** 字段挂在叶子概念上。筛父概念时同样不展开,但这是设计选择。 */
        LEAF_CONCEPT,
        /**
         * 层级边锚在非主键列上。
         *
         * <p>递归展开用「标识列」当节点身份。那一列不唯一时，两个不同的节点
         * 在树里被当成同一个 —— 展开出来的是**另一棵树的影子**：
         * SQL 合法、有数字，只是那棵树不是用户以为的那棵。
         */
        HIERARCHY_ANCHOR,
        /**
         * 层级边所在表没声明主键，锚点没法核对。
         *
         * <p>与 {@link #HIERARCHY_ANCHOR} 分成两类，不是为了措辞，是因为
         * **它们不该有同一个权重**：锚错了一定是错的，没主键只是没法核对。
         * 一个检查项两档权重会让不同模型的分数不可比（同 ADR-0028 的教训）。
         */
        HIERARCHY_ANCHOR_UNVERIFIED
    }

    /**
     * 严重程度。只有两档,因为第三档没法行动。
     *
     * <ul>
     *   <li>{@link #BLOCKING} —— 不改就出不了正确的数:查询被拒,或结果静默不对</li>
     *   <li>{@link #QUALITY} —— 能查,但 agent 和人更容易用错</li>
     * </ul>
     */
    public enum Severity { BLOCKING, QUALITY }

    /**
     * @param code         问题类别。**稳定**,不随文案改变
     * @param severity     严重程度
     * @param relationship 关系名,或 {@code dataset.field}(概念归属类问题)
     * @param problem      问题描述
     * @param suggested    建议(可空)。刻意是文本而不是枚举:
     *                     建议需要解释理由,而理由因模型而异
     */
    public record Finding(
            Code code,
            Severity severity,
            String relationship,
            String problem,
            String suggested
    ) {
        /** 兼容构造器:没写 code 时按「缺基数 + 阻断」处理 —— 那是唯一的旧类别。 */
        public Finding(String relationship, String problem, String suggested) {
            this(Code.MISSING_CARDINALITY, Severity.BLOCKING, relationship, problem, suggested);
        }
    }

    /**
     * 体检（不检查概念归属）。返回全部发现,按严重程度排序。
     *
     * <p>只做与本体无关的检查（关系基数等）。要检查概念归属，
     * 用 {@link #check(SemanticModel, Set)} 或
     * {@link #check(SemanticModel, ConceptClosure, Set)}。
     */
    public static List<Finding> check(SemanticModel model) {
        List<Finding> findings = new ArrayList<>();
        findings.addAll(checkRelationshipsAndMetrics(model));
        return List.copyOf(findings);
    }

    /**
     * 体检（带概念清单）。
     *
     * @param knownConcepts 本体里**真实存在**的概念名。传 {@code null} 表示
     *                      没有本体 —— 概念相关的检查整类跳过。
     *
     *                      <p><b>不能用闭包代替这个概念清单。</b>
     *                      {@code ConceptClosure} 对未知概念返回 {@code {自己}}，
     *                      与「声明了但没有子类型」无法区分。上一版用
     *                      {@code !closure.closureOf(c).contains(c)} 判断
     *                      「概念不存在」—— 那个条件恒为 false，所以
     *                      「概念在本体里不存在」这一类发现**从未真正报出来过**。
     */
    public static List<Finding> check(SemanticModel model, Set<String> knownConcepts) {
        List<Finding> findings = new ArrayList<>();

        if (knownConcepts != null) {
            // 「概念在本体里不存在」—— 闭包展开永远不触发，筛出来的结果不可信。
            // 「存在但没有子类型」是另一类提示，需要闭包才能算，
            // 由 check(model, closure, knownConcepts) 处理。
            for (var ref : ConceptReferences.byConcept(model).entrySet()) {
                String concept = ref.getKey();
                if (knownConcepts.contains(concept)) {
                    continue;
                }
                for (var r : ref.getValue()) {
                    findings.add(new Finding(
                            Code.UNKNOWN_CONCEPT, Severity.BLOCKING,
                            r.name(),
                            "这个概念归属「" + concept + "」在生效的本体里找不到。"
                                    + "按它筛选时不会展开，筛出来的结果不可信。",
                            "先在「本体」里定义 " + concept + " 并发布；"
                                    + "或者把这个字段的归属改成本体里已有的概念。"));
                }
            }
        }

        findings.addAll(checkRelationshipsAndMetrics(model));
        return findings;
    }

    /**
     * 体检，带闭包（可判断「有没有子类型」）与概念清单（可判断「概念是否存在」）。
     *
     * <p>两者缺一不可：
     * <ul>
     *   <li>只有闭包 → 分不清「未知概念」与「叶子概念」</li>
     *   <li>只有清单 → 知道概念存在，不知道它有没有子类型</li>
     * </ul>
     *
     * @param closure       生效本体。{@code null} 表示没有本体，概念检查跳过
     * @param knownConcepts 本体里真实存在的概念名。{@code null} 表示没有本体
     */
    public static List<Finding> check(SemanticModel model,
                                      com.liusongbo.cairn.spec.ir.ConceptClosure closure,
                                      Set<String> knownConcepts) {
        List<Finding> findings = new ArrayList<>();

        if (closure != null && knownConcepts != null) {
            for (var ref : ConceptReferences.byConcept(model).entrySet()) {
                String concept = ref.getKey();
                if (!knownConcepts.contains(concept)) {
                    for (var r : ref.getValue()) {
                        findings.add(new Finding(
                                Code.UNKNOWN_CONCEPT, Severity.BLOCKING,
                                r.name(),
                                "这个概念归属「" + concept + "」在生效的本体里找不到。"
                                        + "按它筛选时不会展开，筛出来的结果不可信。",
                                "先在「本体」里定义 " + concept + " 并发布；"
                                        + "或者把这个字段的归属改成本体里已有的概念。"));
                    }
                } else if (closure.closureOf(concept).size() <= 1) {
                    for (var r : ref.getValue()) {
                        findings.add(new Finding(
                                Code.LEAF_CONCEPT, Severity.QUALITY,
                                r.name(),
                                "这个概念归属「" + concept + "」没有子类型，按它筛选时不会展开。"
                                        + "字段通常应当归属到一个有子类型的父概念上。",
                                "如果本意是「筛父概念时自动含子类型」，把归属改成它的祖先；"
                                        + "如果它就该是叶子，忽略这条。"));
                    }
                }
            }
        }

        findings.addAll(checkRelationshipsAndMetrics(model));
        return findings;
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
     *                <p>不能传 {@link com.liusongbo.cairn.spec.ir.ConceptClosure#none()} 代替：
     *                它对任何概念都返回 {@code {自己}}，大小恒为 1 —— 于是每个
     *                有归属的字段都会被报成「叶子概念」。没本体时「叶子」这个
     *                判断没有依据，必须整类跳过。
     *
     *                <p><b>这个重载不会报「概念不存在」。</b> 窄接口分不清
     *                「未知概念」与「叶子概念」，所以它只报「叶子」这一类提示。
     *                要查存在性，用 {@link #check(SemanticModel, Set)} 传概念清单。
     */
    public static List<Finding> check(SemanticModel model,
                                      com.liusongbo.cairn.spec.ir.ConceptClosure closure) {
        List<Finding> findings = new ArrayList<>();

        // 「有归属但没有子类型」—— 需要闭包才能算。
        // 「概念不存在」这类发现需要概念清单，不在这里报（见方法注释）。
        if (closure != null) {
            for (var ref : ConceptReferences.byConcept(model).entrySet()) {
                String concept = ref.getKey();
                if (closure.closureOf(concept).size() > 1) {
                    continue;
                }
                for (var r : ref.getValue()) {
                    findings.add(new Finding(
                            Code.LEAF_CONCEPT, Severity.QUALITY,
                            r.name(),
                            "这个概念归属「" + concept + "」没有子类型，按它筛选时不会展开。"
                                    + "字段通常应当归属到一个有子类型的父概念上。",
                            "如果本意是「筛父概念时自动含子类型」，把归属改成它的祖先；"
                                    + "如果它就该是叶子，忽略这条。"));
                }
            }
        }

        findings.addAll(checkRelationshipsAndMetrics(model));
        return List.copyOf(findings);
    }

    /**
     * 层级边是否锚在节点的唯一标识上。
     *
     * <p>「唯一」这里用主键判断：模型声明了主键就以它为准；没声明只能提示
     * 无法核对，不能断言错了 —— 缺元数据不等于配错。
     */
    private static List<Finding> checkHierarchyAnchors(SemanticModel model) {
        List<Finding> findings = new ArrayList<>();
        for (var rel : model.relationships()) {
            if (!rel.isHierarchy()) {
                continue;
            }
            var ds = model.dataset(rel.to()).orElse(null);
            if (ds == null) {
                continue;
            }
            String anchor = rel.toFields().get(0);
            if (ds.primaryKey().isEmpty()) {
                findings.add(new Finding(
                        Code.HIERARCHY_ANCHOR_UNVERIFIED, Severity.QUALITY,
                        rel.name(),
                        "层级关系「" + rel.name() + "」的标识列「" + ds.name() + "." + anchor
                                + "」没法核对是不是唯一 —— 这张表没声明主键。"
                                + "标识列不唯一时，层级展开会把两个节点当成同一个。",
                        "给「" + ds.name() + "」声明 primary_key；或确认「" + anchor + "」本身唯一。"));
                continue;
            }
            if (!ds.primaryKey().contains(anchor)) {
                findings.add(new Finding(
                        Code.HIERARCHY_ANCHOR, Severity.BLOCKING,
                        rel.name(),
                        "层级关系「" + rel.name() + "」的标识列是「" + ds.name() + "." + anchor
                                + "」，但它不是这张表的主键（" + String.join(", ", ds.primaryKey())
                                + "）。层级展开拿它当节点身份 —— 列不唯一时会把不同节点并成一个，"
                                + "展开出来的是另一棵树。",
                        "把 to_columns 改成主键列（" + String.join(", ", ds.primaryKey()) + "）。"));
            }
        }
        return findings;
    }

    /** 关系基数检查。与概念无关，三个 check 重载共用。 */
    private static List<Finding> checkRelationshipsAndMetrics(SemanticModel model) {
        List<Finding> findings = new ArrayList<>();
        findings.addAll(checkHierarchyAnchors(model));
        // 逐个关系检查基数。SemanticModel 已经把 UNKNOWN 保留下来了
        // (OssieLoader 没有替规范默认成 ManyToOne,见 ADR-0003)。
        for (var edge : allDeclaredEdges(model)) {
            if (edge.effective() == Cardinality.UNKNOWN) {
                // 反向边的名字带 :reversed 后缀，报给用户时剥掉 ——
                // 用户在 YAML 里写的是原名，让他去找一个带后缀的关系会找不到。
                String name = stripReversed(edge.relationship().name());
                findings.add(new Finding(
                        Code.MISSING_CARDINALITY, Severity.BLOCKING,
                        name,
                        "没有声明 cardinality。所有依赖这条关系的查询都会被拒绝 —— "
                                + "引擎无法证明 join 之后行数不会放大。",
                        suggestCardinality(model, edge.relationship())));
            }
        }
        return findings;
    }

    /**
     * 收集模型里「作者真正声明过」的关系(不含 JoinGraph 自动生成的反向边)。
     *
     * <p>反向边是图遍历用的,不是用户写的,不能对它报「缺基数」——
     * 那会让同一个问题报两次。
     */
    private static List<com.liusongbo.cairn.spec.model.JoinGraph.Edge> allDeclaredEdges(SemanticModel model) {
        Set<String> seen = new LinkedHashSet<>();
        List<com.liusongbo.cairn.spec.model.JoinGraph.Edge> out = new ArrayList<>();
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
                                             com.liusongbo.cairn.spec.model.Relationship r) {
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
