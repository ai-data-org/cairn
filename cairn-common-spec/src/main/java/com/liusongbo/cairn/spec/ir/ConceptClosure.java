package com.liusongbo.cairn.spec.ir;

import java.util.List;
import java.util.Set;

/**
 * 概念闭包的供给方。由本体层实现，编译器只依赖这个接口。
 *
 * <h2>为什么是接口</h2>
 *
 * <p>依赖方向是 {@code cairn-common-ontology → cairn-common-spec}：本体层用语义模型，
 * 而编译器不该反过来依赖本体层 —— 那会让「只想编译、不用本体」的调用方
 * 被迫引入一堆 YAML 解析依赖。
 *
 * <p>所以 spec 定义这个窄接口，ontology 提供实现。
 * 没有本体时编译器拿到的是 {@link #none()}，展开是恒等变换。
 *
 * <h2>接口刻意窄</h2>
 *
 * <p>只有两个方法。本体层内部的 {@code ConceptGraph}、{@code requires} 解析
 * 等细节不暴露 —— 编译器不需要，暴露了就是多余的耦合。
 */
public interface ConceptClosure {

    /**
     * 一个概念的传递闭包，含自身，**向下展开**。
     *
     * <p>不认识的概念返回只含自身 —— 「没在本体里声明」不是错误。
     */
    Set<String> closureOf(String concept);

    /**
     * 一个字段属于哪个概念。没有归属时返回 null。
     *
     * <p>归属信息存在模型里（{@code Field.concept}），这个方法是
     * 让调用方不必自己判空 —— 但实现方通常就是读那个字段。
     */
    default String conceptOf(String fieldRef) {
        return null;
    }

    /** 没有本体：闭包恒为自己，不做任何展开。 */
    static ConceptClosure none() {
        return concept -> concept == null ? Set.of() : Set.of(concept);
    }

    /** 空列表的便捷判断。 */
    static boolean isIdentity(Set<String> closure, String concept) {
        return closure.size() == 1 && closure.contains(concept);
    }

    /** 未实现的方法占位 —— 编译器用不到但接口完整性需要。 */
    default List<String> constraintsOf(String concept) {
        return List.of();
    }
}
