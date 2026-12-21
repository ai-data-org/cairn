package com.liusongbo.cairn.spec.ir;

import com.liusongbo.cairn.spec.model.Field;
import com.liusongbo.cairn.spec.model.SemanticModel;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 按概念闭包展开筛选条件。
 *
 * <h2>它做什么</h2>
 *
 * <p>用户写「部门类别 = TechDept」时，如果本体声明
 * {@code RndDept extends TechDept}，那用户真正要的是
 * {@code 部门类别 IN ('TechDept', 'RndDept')}。
 *
 * <p>展开发生在**编译期**，不是运行时查一遍子类型表 ——
 * 后者会让每个查询多一次数据库往返，而且那个查询本身也需要权限。
 *
 * <h2>只在「有概念归属的字段」上展开</h2>
 *
 * <p>字段的 {@code concept} 来自模型的 {@code nonportable_extensions}
 * （见 ADR-0013）。没有归属的字段不做任何事 —— 那是绝大多数字段。
 *
 * <h2>只展开等值</h2>
 *
 * <p>{@code = 'TechDept'} → {@code IN (...)} 是语义等价的。
 * 但 {@code != 'TechDept'} → {@code NOT IN (...)} <b>不是</b>简单否定 ——
 * 用户说「不是技术体系」通常意思是「不是这个具体概念」，
 * 而他可能不知道 RndDept 是它的子类型。展开会**扩大**排除范围，
 * 而那可能是错的。
 *
 * <p>所以只展开正向等值，其它操作符原样保留。
 */
public final class OntologyExpansion {

    private OntologyExpansion() {
    }

    /**
     * 展开一组筛选条件。
     *
     * @param model   语义模型（查字段的 concept 归属）
     * @param closure 概念闭包。传 {@link ConceptClosure#none()} 表示不展开
     * @param filters 原始条件
     * @return 展开后的条件。**没有变化时返回原列表** —— 避免无谓的拷贝
     */
    public static List<Filter> expand(SemanticModel model, ConceptClosure closure,
                                      List<Filter> filters) {
        if (filters == null || filters.isEmpty()) {
            return filters;
        }

        List<Filter> out = new ArrayList<>(filters.size());
        boolean changed = false;

        for (Filter f : filters) {
            Filter expanded = expandOne(model, closure, f);
            if (expanded != f) {
                changed = true;
            }
            out.add(expanded);
        }

        return changed ? List.copyOf(out) : filters;
    }

    private static Filter expandOne(SemanticModel model, ConceptClosure closure, Filter f) {
        // 只展开等值。见类注释：!= 展开会扩大排除范围
        if (f.operator() != Filter.Operator.EQ) {
            return f;
        }

        String fieldConcept = conceptOf(model, f.field());
        if (fieldConcept == null) {
            return f;
        }

        // 值必须是文本：子类型名是字符串，对数字做闭包展开没有意义
        if (!(f.value() instanceof Filter.Value.Text t)) {
            return f;
        }

        // 整个字段概念的闭包 —— 用来判断「用户选的这个值是不是概念名」
        Set<String> fieldClosure = closure.closureOf(fieldConcept);
        if (!fieldClosure.contains(t.value())) {
            // 不是概念名（比如筛「华东」这种普通值）→ 原样
            return f;
        }

        /*
         * **用值自己的闭包，不是字段概念的闭包。**
         *
         * 字段的 concept 是它所属的**根**概念（Dept），但用户筛的可能是
         * 中间层（TechDept）。两者闭包不同：
         *
         *   closure(Dept)     = {Dept, TechDept, RndDept, SalesDept}
         *   closure(TechDept) = {TechDept, RndDept}
         *
         * 用前者的话，「筛 TechDept」会把 SalesDept 也算进来 ——
         * 那是**扩大了范围**，用户拿到本不该有的数据。
         *
         * 上一版就是这么错的，而测试恰好只断言了「包含 RndDept」，
         * 没断言「不包含 SalesDept」，所以没抓到。
         */
        Set<String> valueClosure = closure.closureOf(t.value());
        if (ConceptClosure.isIdentity(valueClosure, t.value())) {
            // 这个值是个叶子概念，没有子类型 —— 原样
            return f;
        }

        List<Filter.Value> items = valueClosure.stream()
                .sorted()
                .map(v -> (Filter.Value) Filter.Value.text(v))
                .toList();

        return new Filter(f.field(), Filter.Operator.IN, new Filter.Value.List(items));
    }

    /**
     * 字段的概念归属。支持 {@code field} 与 {@code dataset.field} 两种写法。
     */
    static String conceptOf(SemanticModel model, String fieldRef) {
        var lookup = model.lookupField(fieldRef);
        if (lookup instanceof SemanticModel.FieldLookup.Found found) {
            Field field = found.field();
            return field.hasConcept() ? field.concept() : null;
        }
        return null;
    }
}
