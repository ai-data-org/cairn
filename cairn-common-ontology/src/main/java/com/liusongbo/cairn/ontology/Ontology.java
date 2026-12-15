package com.liusongbo.cairn.ontology;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * 本体：子类型闭包与约束查询。
 *
 * <h2>它不生成 SQL</h2>
 *
 * <p>本体只回答两个问题（设计文档 §4.3）：
 * <ol>
 *   <li>一个概念的传递闭包（含自身，**向下展开**）</li>
 *   <li>一个概念的约束表达式</li>
 * </ol>
 *
 * <p>把闭包变成 {@code field IN (...)} 是编译器的事。这样本体与 SQL 解耦，
 * 两者能独立测试 —— 而且本体将来能服务别的场景（实体解析、血缘）。
 *
 * <h2>这版不做的</h2>
 *
 * <p>见 ADR-0013：{@code identify_by} 与 {@code derived_by}（含递归）不实现。
 * 递归的人为代价是三方言语义差异 + 环检测 + 终止性验证，
 * 而做一半比不做更危险 —— 会在某个库上静默返回错误的闭包。
 */
public final class Ontology implements com.liusongbo.cairn.spec.ir.ConceptClosure {

    private static final ObjectMapper YAML = YAMLMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private final String name;
    private final ConceptGraph graph;

    private Ontology(String name, ConceptGraph graph) {
        this.name = name;
        this.graph = graph;
    }

    /** 从文档建本体。 */
    public static Ontology of(OssieOntologyDocument doc) {
        return new Ontology(doc.name(), ConceptGraph.of(doc.ontology()));
    }

    /** 从文件加载。 */
    public static Ontology load(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return load(in, file.toString());
        }
    }

    /** 从类路径资源加载。 */
    public static Ontology loadResource(String resource) throws IOException {
        try (InputStream in = Ontology.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException("找不到资源：" + resource);
            }
            return load(in, resource);
        }
    }

    public static Ontology load(InputStream in, String origin) throws IOException {
        OssieOntologyDocument doc;
        try {
            doc = YAML.readValue(in, OssieOntologyDocument.class);
        } catch (JacksonException e) {
            throw new IOException("解析本体失败 [" + origin + "]：" + e.getMessage(), e);
        }
        try {
            return of(doc);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("[" + origin + "] " + e.getMessage(), e);
        }
    }

    /** 空本体。没有声明任何概念时用 —— 闭包退化成「只有自己」。 */
    public static Ontology empty() {
        return new Ontology("<empty>", ConceptGraph.of(List.of()));
    }

    public String name() {
        return name;
    }

    /**
     * 一个概念的传递闭包，**含自身，向下展开**。
     *
     * <p>不认识的概念返回它自己 —— 「这个字段没在本体里声明」
     * 不该让查询失败，它只是没有继承关系。
     */
    @Override
    public Set<String> closureOf(String concept) {
        return graph.closureOf(concept);
    }

    /** 这个概念自己声明的约束。 */
    public List<String> constraintsOf(String concept) {
        return graph.requiresOf(concept);
    }

    /** 这个概念的全部约束，含从父概念继承的。 */
    public List<String> allConstraintsOf(String concept) {
        return graph.allRequiresOf(concept);
    }

    public boolean hasConcept(String concept) {
        return graph.has(concept);
    }

    public Set<String> concepts() {
        return graph.allConcepts();
    }

    /**
     * 概念的完整信息，供编辑器做下拉与层级展示。
     *
     * @param concept  概念名
     * @param type     EntityType / ValueType
     * @param parents  直接父概念
     * @param children 直接子概念
     * @param requires 自身声明的约束
     */
    public record ConceptInfo(String concept, String type, List<String> parents,
                              Set<String> children, List<String> requires) {
    }

    /** 全部概念及其关系。编辑器用它渲染下拉与层级。 */
    public List<ConceptInfo> conceptInfos() {
        return graph.allConcepts().stream()
                .map(n -> {
                    var node = graph.node(n);
                    return new ConceptInfo(
                            n,
                            node == null ? "EntityType" : node.type(),
                            node == null ? List.of() : node.parents(),
                            node == null ? Set.of() : node.children(),
                            node == null ? List.of() : node.requires());
                })
                .sorted(java.util.Comparator.comparing(ConceptInfo::concept))
                .toList();
    }

    /** 有子概念的概念数量。用于诊断 —— 「这个本体真的建起层级了吗」。 */
    public int conceptsWithChildren() {
        return (int) graph.allConcepts().stream()
                .filter(c -> !graph.closureOf(c).equals(Set.of(c)))
                .count();
    }
}
