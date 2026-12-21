package com.liusongbo.cairn.web.dto;

import java.util.List;

/**
 * 本体中的一个概念，供配置台编辑器做下拉与层级展示。
 *
 * @param concept  概念名
 * @param type     概念类型（EntityType / ValueType）
 * @param parents  直接父概念
 * @param children 直接子概念
 * @param requires 自身声明的约束
 * @param refCount 有多少个已发布模型字段声明了「属于这个概念」
 * @param refs     引用它的字段名（{@code 数据集.字段}）
 */
public record ConceptView(
        String concept,
        String type,
        List<String> parents,
        List<String> children,
        List<String> requires,
        int refCount,
        List<String> refs) {
}
