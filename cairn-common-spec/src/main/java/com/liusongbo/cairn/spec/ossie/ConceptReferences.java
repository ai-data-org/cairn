package com.liusongbo.cairn.spec.ossie;

import com.liusongbo.cairn.spec.ir.ConceptClosure;
import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.Field;
import com.liusongbo.cairn.spec.model.SemanticModel;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 概念与模型字段之间的**引用关系** —— 本体看不到模型，这份关系只能扫模型得到。
 *
 * <h2>为什么单独一个类</h2>
 *
 * <p>概念归属记录在模型上（{@link Field#concept()}，来自
 * {@code nonportable_extensions}），本体对它一无所知。于是「这个概念被谁用了」
 * 只能扫模型。散在 UI 与发布流程里各写一遍，迟早会有一处漏扫。
 *
 * <p>它有两个消费方，语义不同但算的是同一张表：
 *
 * <ul>
 *   <li><b>配置台</b>要「这个概念有多少字段在用」—— 纯读，用于删除前提示</li>
 *   <li><b>发布</b>要「模型声明的概念在本体里都存在吗」—— 门禁，不存在就拒</li>
 * </ul>
 *
 * <h2>它不解析本体</h2>
 *
 * <p>只回答「模型声明了哪些概念」。这些概念在本体里是否存在，由调用方传
 * 概念清单或闭包来判断 —— 依赖方向不能让 spec 反过来依赖 ontology。
 */
public final class ConceptReferences {

    private ConceptReferences() {
    }

    /**
     * 一个字段的概念归属。
     *
     * @param dataset 字段所在 dataset
     * @param field   字段名
     * @param concept 它声明的概念名。**带上它**：报告悬空时用户需要知道
     *                「这个字段挂的是哪个不存在的概念」，只说字段名不够
     */
    public record Reference(String dataset, String field, String concept) {
        /** 给用户看的全名。 */
        public String name() {
            return dataset + "." + field;
        }
    }

    /**
     * 模型里所有「字段 → 概念」的归属，按概念名分组（键有序，输出稳定）。
     *
     * <p>每个概念下的引用也排序 —— 否则 UI 每次刷新顺序都变。
     */
    public static Map<String, List<Reference>> byConcept(SemanticModel model) {
        Map<String, List<Reference>> out = new TreeMap<>();
        if (model == null) {
            return out;
        }
        for (Dataset ds : model.datasets().values()) {
            for (Field f : ds.fields()) {
                if (!f.hasConcept()) {
                    continue;
                }
                out.computeIfAbsent(f.concept(), k -> new ArrayList<>())
                        .add(new Reference(ds.name(), f.name(), f.concept()));
            }
        }
        out.replaceAll((k, v) -> v.stream()
                .sorted(Comparator.comparing(Reference::name))
                .toList());
        return out;
    }

    /** 概念名 → 引用它的字段数。UI 的计数列用它。 */
    public static Map<String, Integer> counts(SemanticModel model) {
        Map<String, Integer> out = new LinkedHashMap<>();
        byConcept(model).forEach((concept, refs) -> out.put(concept, refs.size()));
        return out;
    }

    /**
     * 模型声明了、但本体里**不存在**的概念。
     *
     * <h2>为什么这必须拦住</h2>
     *
     * <p>拼错一个概念名不会有任何报错。编译期 {@code closureOf(未知)} 返回
     * {@code {自己}}，展开退化成恒等变换 —— 查询照跑，只是「筛父概念自动含
     * 子类型」悄悄失效。用户拿到「只筛了一个值」的结果，却以为是整棵子树。
     *
     * <p>这正是项目一直在防的那类失败：看起来正常的错答案。所以发布时拦。
     *
     * @param knownConcepts 本体里**真实存在**的概念名。
     *                      **不能用 {@code closureOf} 的结果代替** ——
     *                      窄接口对未知概念返回 {@code {自己}}，与「声明了但没
     *                      子类型」无法区分，用它判断会永远得出「都存在」。
     *
     *                      <p><b>空集不是「没有本体」。</b> 传空集表示「本体已启用、
     *                      但一个概念都没有」—— 此时任何概念归属都是悬空。
     *                      要在「没有本体」时不检查，由调用方决定**不调用本方法**
     *                      （{@code null} 同样表示没有本体）。
     *
     *                      <p>上一版把「空集」也当成「没有本体」，导致同一个状态
     *                      在发布校验里放行、在体检里报错。现在语义只留一种。
     * @return 悬空的引用，按概念名与字段名排序。空表示没有悬空
     */
    public static List<Reference> dangling(SemanticModel model, Set<String> knownConcepts) {
        if (model == null || knownConcepts == null) {
            // null 表示没有本体：模型可以不用本体，不检查。
            return List.of();
        }
        List<Reference> out = new ArrayList<>();
        byConcept(model).forEach((concept, refs) -> {
            if (!knownConcepts.contains(concept)) {
                out.addAll(refs);
            }
        });
        out.sort(Comparator.comparing(Reference::name));
        return out;
    }

    /**
     * 一套新本体发布后，**哪些已发布模型会变成悬空**。
     *
     * <h2>为什么这个方向只报告不拦截</h2>
     *
     * <p>模型侧拦住「声明了本体里没有的概念」是合理的：那是模型自己的文档
     * 不自洽。但反向拦截（本体不许删被引用的概念）会让两个各自独立版本的
     * 聚合根互相卡住（ADR-0014）：一个不再维护的模型就永久锁死某个概念，
     * 紧急修复也被别人排期。所以这里只算影响面，由人决定。
     *
     * @param knownConcepts 新本体里真实存在的概念名（空集表示新本体没有概念）
     * @param published     **已发布**模型：模型名 → 模型。草稿不算 ——
     *                      它还没生效，算进来会让影响面看起来比实际严重
     * @return 按模型名分组的影响面，空表示这次发布不会破坏任何已发布模型
     */
    public static Map<String, List<Reference>> impactOnPublish(
            Map<String, SemanticModel> published, Set<String> knownConcepts) {
        Map<String, List<Reference>> out = new java.util.LinkedHashMap<>();
        if (published == null || knownConcepts == null) {
            return out;
        }
        for (var e : published.entrySet()) {
            List<Reference> broken = dangling(e.getValue(), knownConcepts);
            if (!broken.isEmpty()) {
                out.put(e.getKey(), broken);
            }
        }
        return out;
    }

    /**
     * 模型声明了、但闭包不认识的概念。
     *
     * <p><b>已知局限：</b> {@link ConceptClosure} 的窄接口无法区分「未知概念」
     * 与「已知但无子类型」—— 两者都返回 {@code {自己}}。所以本方法只能
     * 用「闭包>1」判断「这个概念有子类型」，做不到「这个概念不存在」。
     *
     * <p>要检查存在性，用 {@link #dangling(SemanticModel, Set)} 并传概念清单。
     * 保留这个重载是为了让调用方在只拿到闭包时不至于无从下手 ——
     * 它返回的是「声明了但没有子类型的字段」，那是另一类提示，不是错误。
     */
    public static List<Reference> withoutSubtypes(SemanticModel model,
                                                  ConceptClosure closure) {
        if (model == null || closure == null) {
            return List.of();
        }
        List<Reference> out = new ArrayList<>();
        byConcept(model).forEach((concept, refs) -> {
            if (closure.closureOf(concept).size() <= 1) {
                out.addAll(refs);
            }
        });
        out.sort(Comparator.comparing(Reference::name));
        return out;
    }
}
