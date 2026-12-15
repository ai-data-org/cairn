package com.liusongbo.cairn.spec.tool;

import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.ExpressionInspector;
import com.liusongbo.cairn.spec.model.Field;
import com.liusongbo.cairn.spec.model.Metric;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.ModelLint;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 模型健康度：给「这个模型现在能用吗、用起来稳吗」一个**确定的**答案。
 *
 * <h2>为什么要有分数，又不能只有一个分数</h2>
 *
 * <p>一个 78 分的模型说明不了任何事。用户看完会问「78 是好还是不好」，
 * 而这个问题没有答案 —— 分数高低本身不指回任何动作。
 *
 * <p>所以这里的分数是**派生的**，不是主产品：
 *
 * <ul>
 *   <li>主产品是 {@link #checks()} 里那组检查项，每条都点名一件具体的事</li>
 *   <li>分数只是它们的加权和，用来在一屏里排优先级</li>
 *   <li>每个扣分项都带 {@link Check#detail}，说清扣的是哪几条、怎么修</li>
 * </ul>
 *
 * <p>用户真正会做的是「把那三条补齐」，然后分数自己变成 100。反过来
 * 「想办法把分数弄高」在这个模型里不存在 —— 没有可调的旋钮。
 *
 * <h2>为什么分「能不能用」与「好不好用」两档</h2>
 *
 * <p>一个模型可以 100 分却查不了（缺基数：分数怎么算都不该高），
 * 也可以 60 分但完全正确（有叶子概念：筛父概念不展开，是设计选择不是错误）。
 * 把两者揉进一个数字，得到的是一个既不告诉你「能不能查」、也不告诉你
 * 「值不值得改」的数。所以 {@link Health#usable()} 单独回答第一个问题。
 *
 * <h2>确定性</h2>
 *
 * <p>同样的模型文档永远得到同样的分数与同样的检查项顺序。没有随机，
 * 没有时间，没有「上次跑的结果」。这样界面才能做「和上次比变了什么」，
 * 定时体检才能「只在结论变化时通知」。
 */
public final class ModelHealth {

    private ModelHealth() {
    }

    /**
     * 一个检查项。
     *
     * @param id       稳定标识。界面用它做折叠状态、体检通知做对比 ——
     *                 <b>不能用 title</b>，措辞会改
     * @param title    一句话说明在查什么
     * @param why      「为什么这是个问题」。这一栏不是可选的 ——
     *                 只说「有问题」而不说「会出什么错」的体检报告没人看
     * @param pass     这项过了吗
     * @param detail   没过时，具体是哪些地方。**为空表示「过了」**；
     *                 没过却列不出具体位置，说明这项检查本身有问题
     * @param weight   这项占多少分（0–100）。严重项权重高
     * @param severity 与 lint 同一套两档：阻断 / 质量
     */
    public record Check(
            String id,
            String title,
            String why,
            boolean pass,
            List<String> detail,
            int weight,
            ModelLint.Severity severity
    ) {
        public Check {
            detail = detail == null ? List.of() : List.copyOf(detail);
            if (weight < 0 || weight > 100) {
                throw new IllegalArgumentException("权重必须在 0–100 之间：" + weight);
            }
            // 没过却列不出具体位置，等于报告了一句「有问题」，用户无从下手。
            // 那比不报还糟 —— 它会让人开始忽略这份报告。
            if (!pass && detail.isEmpty()) {
                throw new IllegalArgumentException(
                        "检查项「" + id + "」没过，但没有列出具体位置");
            }
        }
    }

    /**
     * 体检结论。
     *
     * @param score        0–100。**满分不代表模型业务上对** —— 它只代表
     *                     这一组结构性检查全都过了
     * @param checks       全部检查项，按「失败在前、权重高的在前」排序
     * @param blocking     「不改就出不了正确的数」的失败项数
     * @param quality      「能查但容易用错」的失败项数
     */
    public record Health(
            int score,
            List<Check> checks,
            int blocking,
            int quality
    ) {
        public Health {
            checks = checks == null ? List.of() : List.copyOf(checks);
        }

        /**
         * 这个模型现在能不能放心查。
         *
         * <p><b>只看阻断项，不看分数。</b> 一个 85 分、但有一条缺基数的模型
         * 是不能用的 —— 那条基数会让所有依赖它的查询被拒。而一个 70 分、
         * 阻断项为零的模型可以放心用，剩下的只是「用起来容易错」。
         */
        public boolean usable() {
            return blocking == 0;
        }

        /** 失败项。界面按它渲染「要修什么」。 */
        public List<Check> failing() {
            return checks.stream().filter(c -> !c.pass()).toList();
        }
    }

    /**
     * 体检一个已解析的模型。
     *
     * @param model 已通过 {@code ModelStore.validate} 的模型
     * @param lint  静态体检的结果。传空列表表示没做（没有本体时的概念类检查）
     */
    public static Health of(SemanticModel model, List<ModelLint.Finding> lint) {
        List<Check> checks = new ArrayList<>();

        checks.add(cardinalityCheck(lint));
        checks.add(danglingConceptCheck(lint));
        checks.add(leafConceptCheck(lint));
        checks.add(descriptionCheck(model));
        checks.add(primaryKeyCheck(model));
        checks.add(metricExpressionCheck(model));
        checks.add(metricDescriptionCheck(model));
        checks.add(hierarchyAnchorCheck(lint));
        checks.add(hierarchyAnchorUnverifiedCheck(lint));

        // 排序：失败在前；同为失败时阻断在前；再按权重降序。
        // 界面直接按这个顺序渲染，不需要再排一次 —— 两处排序迟早会不一致。
        List<Check> sorted = checks.stream()
                .sorted((a, b) -> {
                    if (a.pass() != b.pass()) {
                        return a.pass() ? 1 : -1;
                    }
                    if (a.severity() != b.severity()) {
                        return a.severity() == ModelLint.Severity.BLOCKING ? -1 : 1;
                    }
                    return Integer.compare(b.weight(), a.weight());
                })
                .toList();

        int total = sorted.stream().mapToInt(Check::weight).sum();
        int lost = sorted.stream().filter(c -> !c.pass()).mapToInt(Check::weight).sum();
        // 总分归一化到 100。权重之和为 0 是不可能的（有固定检查项），
        // 但除零要有明确行为而不是 NaN。
        int score = total == 0 ? 100 : (int) Math.round((total - lost) * 100.0 / total);

        int blocking = (int) sorted.stream()
                .filter(c -> !c.pass() && c.severity() == ModelLint.Severity.BLOCKING)
                .count();
        int quality = (int) sorted.stream()
                .filter(c -> !c.pass() && c.severity() == ModelLint.Severity.QUALITY)
                .count();

        return new Health(score, sorted, blocking, quality);
    }

    /**
     * 基数缺失 —— 唯一一项真正「不修就不能用」的检查。
     *
     * <p>权重 35：它是分数里最大的一块，因为它的后果是**查询被拒**，
     * 不是「结果不够漂亮」。别的项全过、这一项没过，分数也只能到 65 ——
     * 那正是我们想传递的信号：能跑不等于能信。
     */
    private static Check cardinalityCheck(List<ModelLint.Finding> lint) {
        List<String> missing = lint.stream()
                .filter(f -> f.code() == ModelLint.Code.MISSING_CARDINALITY)
                .map(ModelLint.Finding::relationship)
                .toList();
        return new Check(
                "cardinality",
                "关系都声明了基数",
                "没声明 cardinality 的关系，所有依赖它的查询都会被拒绝 —— "
                        + "引擎无法证明 join 之后行数不会放大。",
                missing.isEmpty(),
                missing,
                35,
                ModelLint.Severity.BLOCKING);
    }

    /**
     * 悬空概念：字段挂在本体里不存在的概念上。
     *
     * <p>**这是最坏的一类失败**：查询照跑、结果看起来正常，但「筛父概念自动含
     * 子类型」悄悄失效，用户拿到的是「只筛了这一个值」。所以它是阻断项。
     *
     * <p>与「叶子概念」拆成两个独立检查项，而不是一个检查项的两档 ——
     * 后者会让同一项在不同模型上权重不同（15 或 5），分数就不可比了。
     */
    private static Check danglingConceptCheck(List<ModelLint.Finding> lint) {
        List<String> unknown = lint.stream()
                .filter(f -> f.code() == ModelLint.Code.UNKNOWN_CONCEPT)
                .map(ModelLint.Finding::relationship)
                .toList();
        return new Check(
                "concept_dangling",
                "概念归属都能在本体里找到",
                "指向不存在概念的字段，按它筛选时不会展开 —— "
                        + "查询照常返回，但结果是「只筛了这一个值」，不是整棵子树。",
                unknown.isEmpty(),
                unknown,
                15,
                ModelLint.Severity.BLOCKING);
    }

    /**
     * 叶子概念：字段挂在没有子类型的概念上。
     *
     * <p>质量项，不是错误 —— 那可能是刻意的设计。但如果模型作者的本意是
     * 「筛父概念时自动含子类型」，归属该改到祖先上。
     */
    private static Check leafConceptCheck(List<ModelLint.Finding> lint) {
        List<String> leaf = lint.stream()
                .filter(f -> f.code() == ModelLint.Code.LEAF_CONCEPT)
                .map(ModelLint.Finding::relationship)
                .toList();
        return new Check(
                "concept_leaf",
                "概念归属落在有子类型的父概念上",
                "挂在叶子概念上的字段，筛父概念时不会展开子类型。"
                        + "如果本意是「筛父概念自动含子类型」，归属该改到祖先上。",
                leaf.isEmpty(),
                leaf,
                5,
                ModelLint.Severity.QUALITY);
    }

    /**
     * dataset 说明。
     *
     * <p>为什么这里也算「健康」而不是「文档美观」：agent 选表靠的正是
     * 这段说明。没有说明的 dataset，agent 只能按名字猜 —— 那就是猜错的开端。
     * 权重给 10 而不是 0，因为它有真实的后果，但没有它查询照样是对的。
     */
    private static Check descriptionCheck(SemanticModel model) {
        List<String> missing = model.datasets().values().stream()
                .filter(d -> !d.hasDescription())
                .map(Dataset::name)
                .toList();
        return new Check(
                "dataset_description",
                "每个 dataset 都有说明",
                "agent 与同事选表靠的是这段说明。没有它只能按表名猜，"
                        + "而猜错表是「数字看着对、其实取错了源」的常见成因。",
                missing.isEmpty(),
                missing,
                8,
                ModelLint.Severity.QUALITY);
    }

    /**
     * 主键。
     *
     * <p>主键为空时：分治聚合判不出哪张表是事实表，fan trap 判定退化成
     * 「按有没有 measure 猜」（见 Dataset.DatasetKind.UNKNOWN）。
     * 权重 10 —— 它影响判定精度，但不至于让查询直接失败。
     */
    private static Check primaryKeyCheck(SemanticModel model) {
        List<String> missing = model.datasets().values().stream()
                // 只有事实表必须有主键：维度表的主键在 Ossie 里也是可选的，
                // 而 JOIN 的目标侧没有主键只影响基数推断，不影响它自己的聚合
                .filter(d -> d.kind() == Dataset.DatasetKind.FACT && d.primaryKey().isEmpty())
                .map(Dataset::name)
                .toList();
        return new Check(
                "primary_key",
                "事实表声明了主键",
                "没有主键的事实表，分治聚合判不出它是事实表 —— "
                        + "fan trap 检测会退化成「按有没有 measure 猜」。",
                missing.isEmpty(),
                missing,
                5,
                ModelLint.Severity.QUALITY);
    }

    /**
     * 悬空字段引用：指标的表达式提到了不存在的字段。
     *
     * <p>这一项查的是「表达式里出现的名字是不是这个 dataset 的字段」。
     * 权重 15，比说明高：指标算错是**数字错**，比 agent 选错表更直接。
     */
    private static Check metricExpressionCheck(SemanticModel model) {
        List<String> bad = new ArrayList<>();
        for (Metric m : model.metrics().values()) {
            if (!m.isDatasetScoped()) {
                continue;  // 跨表指标查不了，跳过而不是误报
            }
            Dataset d = model.datasets().get(m.owner());
            if (d == null) {
                continue;  // 构造时已校验过 owner 存在，这里防御
            }
            Set<String> fieldNames = new LinkedHashSet<>();
            for (Field f : d.fields()) {
                fieldNames.add(f.name());
            }
            // 表达式里引用的字段：只认「这个 dataset 的已知字段」。
            // 反过来查「有没有未知标识符」是不行的 —— 函数名、关键字、
            // 字面量都会被当成未知标识符。见 ExpressionInspector 的注释。
            Set<String> referenced = ExpressionInspector.referencedFields(
                    m.expression(), d.name(), fieldNames);
            if (referenced.isEmpty() && !fieldNames.isEmpty()) {
                // 表达式一个本表字段都没提 —— 要么是常量指标，要么写错了表名
                bad.add(m.name() + "：表达式里没有引用 " + d.name() + " 的任何字段");
            }
        }
        return new Check(
                "metric_expression",
                "指标表达式引用了本表的字段",
                "一个字段都不引用，通常意味着表达式写错了表名或列名 —— "
                        + "查询能跑，但算的不是你以为的东西。",
                bad.isEmpty(),
                bad,
                12,
                ModelLint.Severity.QUALITY);
    }

    /**
     * 层级边锚在非主键列上。
     *
     * <p>权重 13 且是**阻断项**：展开用的是另一棵树，数字看着完全正常 ——
     * 这是本项目最怕的那类失败。
     */
    private static Check hierarchyAnchorCheck(List<ModelLint.Finding> lint) {
        List<String> bad = lint.stream()
                .filter(f -> f.code() == ModelLint.Code.HIERARCHY_ANCHOR)
                .map(ModelLint.Finding::relationship)
                .toList();
        return new Check(
                "hierarchy_anchor",
                "层级边锚在节点主键上",
                "层级展开拿「标识列」当节点身份。那一列不唯一时，两个节点在树里"
                        + "被当成同一个 —— 展开出来的是另一棵树，而数字看起来正常。",
                bad.isEmpty(),
                bad,
                13,
                ModelLint.Severity.BLOCKING);
    }

    /**
     * 层级边所在表没声明主键 —— 锚点没法核对。
     *
     * <p>权重 3 且是质量项：缺元数据不等于配错，但补上主键就能被检查。
     */
    private static Check hierarchyAnchorUnverifiedCheck(List<ModelLint.Finding> lint) {
        List<String> unverified = lint.stream()
                .filter(f -> f.code() == ModelLint.Code.HIERARCHY_ANCHOR_UNVERIFIED)
                .map(ModelLint.Finding::relationship)
                .toList();
        return new Check(
                "hierarchy_anchor_unverified",
                "层级边所在表声明了主键",
                "没有主键就核对不了锚点是否唯一。锚点不唯一时展开的是另一棵树，"
                        + "而那不会报错。",
                unverified.isEmpty(),
                unverified,
                3,
                ModelLint.Severity.QUALITY);
    }

    /** 指标说明。权重 5：有真实后果，但比上面几项轻。 */
    private static Check metricDescriptionCheck(SemanticModel model) {
        List<String> missing = model.metrics().values().stream()
                .filter(m -> m.description() == null)
                .map(Metric::name)
                .toList();
        return new Check(
                "metric_description",
                "每个指标都有说明",
                "agent 回答「这个指标是什么意思」靠的就是它。没有说明时，"
                        + "agent 只能从表达式反推口径 —— 那是最容易答错的一类问题。",
                missing.isEmpty(),
                missing,
                4,
                ModelLint.Severity.QUALITY);
    }

    /**
     * 把体检结果整理成「模型名 → 结论」，供列表页一次性取。
     *
     * <p>放在这里而不是运行时：它是纯函数，测试不需要起库。
     */
    public static Map<String, Health> ofAll(Map<String, SemanticModel> models,
                                            Map<String, List<ModelLint.Finding>> lintByModel) {
        Map<String, Health> out = new LinkedHashMap<>();
        for (var e : models.entrySet()) {
            out.put(e.getKey(), of(e.getValue(),
                    lintByModel.getOrDefault(e.getKey(), List.of())));
        }
        return out;
    }
}
