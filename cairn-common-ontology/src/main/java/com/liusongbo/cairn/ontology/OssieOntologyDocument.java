package com.liusongbo.cairn.ontology;

import java.util.List;

/**
 * Ossie 本体文档的原始映射。
 *
 * <p>对应 {@code ontology/ontology.md} 的 schema。只映射 Cairn 这一版**用到**的部分：
 * concept / extends / requires。其余字段（{@code verbalizes}、{@code roles}、
 * {@code identify_by}、{@code derived_by}）保留在文档里由别的工具读取，
 * 这里不解析 —— 见 ADR-0013。
 *
 * <p>这个取舍的理由与 {@code OssieLoader} 对 json 的处理一致：
 * 只映射用得上的，不认识的不映射。区别在于这里是**刻意不认**（推迟），
 * 而不是「还没实现」。
 */
public record OssieOntologyDocument(
        String name,
        String description,
        List<Concept> ontology
) {

    public OssieOntologyDocument {
        ontology = ontology == null ? List.of() : List.copyOf(ontology);
    }

    /**
     * 一个概念。
     *
     * @param concept   概念名。本体内唯一
     * @param type      EntityType / ValueType
     * @param extends_  父概念列表。**注意字段名带下划线** ——
     *                  Ossie 用 {@code extends}，而那是 Java 关键字，
     *                  Jackson 通过 {@code @JsonProperty} 映射
     * @param requires  约束表达式。这版只暴露，不自动应用（ADR-0013）
     */
    public record Concept(
            String concept,
            String type,
            @com.fasterxml.jackson.annotation.JsonProperty("extends")
            List<String> extends_,
            List<String> requires,
            String description
    ) {
        public Concept {
            extends_ = extends_ == null ? List.of() : List.copyOf(extends_);
            requires = requires == null ? List.of() : List.copyOf(requires);
        }

        /** 是否是实体类型（相对于值类型）。 */
        public boolean isEntityType() {
            return "EntityType".equals(type);
        }
    }
}
