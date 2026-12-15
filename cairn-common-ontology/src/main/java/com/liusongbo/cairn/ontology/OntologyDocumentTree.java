package com.liusongbo.cairn.ontology;

import tools.jackson.databind.JsonNode;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;
import tools.jackson.dataformat.yaml.YAMLWriteFeature;


import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 本体文档的**保真**读写：表单编辑用。见 ADR-0021。
 *
 * <h2>为什么不能直接序列化 {@link OssieOntologyDocument}</h2>
 *
 * <p>那个 record 只映射了 Cairn 这一版用到的字段（{@code concept} /
 * {@code type} / {@code extends} / {@code requires} / {@code description}）。
 * 直接往返会出两类问题，都实测过：
 *
 * <ol>
 *   <li><b>丢字段</b>：{@code identify_by} / {@code derived_by} 这类
 *       我们「刻意不认」的字段，解析时被丢弃，序列化后消失。
 *       别的工具（以及用户自己）写进去的东西就这么没了</li>
 *   <li><b>造字段</b>：Jackson 会把 {@code isEntityType()} 当成
 *       {@code entityType} 属性序列化出来；{@code extends: []} 会被
 *       补到每个概念上。产出的是**不合法也不干净**的 Ossie 文档</li>
 * </ol>
 *
 * <h2>做法：以 JSON 树为基准</h2>
 *
 * <p>读的时候保留整棵树（未知字段原样在里面），表单只改它认识的节点，
 * 序列化时把整棵树写回去。这样未知字段天然保留 —— 不需要枚举它们。
 *
 * <h2>代价</h2>
 *
 * <p>格式会重排：缩进、引号风格、键顺序都会变（Jackson 保留插入顺序，
 * 但输入是解析出来的树）。**注释会丢** —— 这是 ADR-0021 明确接受的，
 * 并在 UI 上提示。
 */
public final class OntologyDocumentTree {

    /** 读：宽松解析（不认识的不报错，原样留在树里）。 */
    private static final ObjectMapper READER = YAMLMapper.builder().build();

    /**
     * 写：去掉 YAML 文档起始标记（{@code ---}）。
     *
     * <h2>为什么**不**用 {@code MINIMIZE_QUOTES}</h2>
     *
     * <p>它会改变类型：实测 {@code "123"} 被写成 {@code 123}、
     * {@code "0.3.0.dev0"} 丢掉引号。前者是字符串变数字 —— 往返之后
     * 语义就变了。省那几个引号不值得。
     *
     * <p>代价是 {@code name: "sales"} 这类字符串也带引号，读起来吵一点。
     * 但**不改变语义**永远优先于好看。
     */
    private static final ObjectMapper WRITER = YAMLMapper.builder()
            .disable(YAMLWriteFeature.WRITE_DOC_START_MARKER)
            .build();

    private OntologyDocumentTree() {
    }

    /**
     * 解析成树。**失败抛 IllegalArgumentException**，消息是给人看的。
     *
     * @throws IllegalArgumentException 文档不是合法 YAML，或顶层不是映射
     */
    public static ObjectNode parse(String doc) {
        if (doc == null || doc.isBlank()) {
            // 空文档是合法的起点：新建本体时用户可能从零开始
            return JsonNodeFactory.instance.objectNode();
        }
        JsonNode root;
        try {
            root = READER.readTree(doc);
        } catch (JacksonException e) {
            throw new IllegalArgumentException(
                    "本体文档不是合法 YAML：" + firstLine(e.getMessage()), e);
        }
        // 空文档、只有注释 —— readTree 返回 null（不是 NullNode）。
        // 这也是合法的起点：新建本体时用户可能从零开始。
        if (root == null || root.isNull() || root.isMissingNode()) {
            return JsonNodeFactory.instance.objectNode();
        }
        if (!root.isObject()) {
            throw new IllegalArgumentException("本体文档顶层必须是映射（key: value），不是数组或标量");
        }
        return (ObjectNode) root;
    }

    private static String firstLine(String message) {
        return message == null ? "" : message.split("\n")[0];
    }

    /** 序列化回 YAML。 */
    public static String write(ObjectNode tree) {
        try {
            String yaml = WRITER.writeValueAsString(tree);
            // Jackson 的 YAML 输出冗长空行，收一下，让 diff 更可读
            return yaml.replaceAll("(?m)^\\s*\n", "");
        } catch (tools.jackson.core.JacksonException e) {
            // 树是我们自己建的，写不出去是 bug
            throw new IllegalStateException("序列化本体文档失败：" + e.getMessage(), e);
        }
    }

    // ────────────────────────────────────────────────────────
    // 概念的读写 —— 表单只需要这些
    // ────────────────────────────────────────────────────────

    /**
     * 从树里读概念列表。
     *
     * <p>**未知字段不读也不丢** —— 它们留在树里，序列化时原样带出。
     * 这里只取表单要显示的那几个。
     */
    public static List<ConceptView> concepts(ObjectNode tree) {
        List<ConceptView> out = new ArrayList<>();
        JsonNode arr = tree.get("ontology");
        if (arr == null || !arr.isArray()) {
            return out;
        }
        for (JsonNode n : arr) {
            if (!n.isObject()) {
                continue;
            }
            out.add(new ConceptView(
                    text(n, "concept"),
                    text(n, "type"),
                    strings(n, "extends"),
                    strings(n, "requires"),
                    text(n, "description")));
        }
        return out;
    }

    /**
     * 一个概念在表单里能编辑的部分。
     *
     * <p>{@code type} 为 null 时按 {@code EntityType} 处理（Ossie 的默认）。
     */
    public record ConceptView(
            String concept,
            String type,
            List<String> extends_,
            List<String> requires,
            String description
    ) {
        public ConceptView {
            extends_ = extends_ == null ? List.of() : List.copyOf(extends_);
            requires = requires == null ? List.of() : List.copyOf(requires);
        }

        /** 表单提交时的构造：补齐默认。 */
        public static ConceptView of(String concept, String type,
                                     List<String> extendsParents, String description) {
            return new ConceptView(concept,
                    type == null || type.isBlank() ? "EntityType" : type,
                    extendsParents, List.of(), description);
        }
    }

    /**
     * 用表单提交的概念列表替换文档里的概念。
     *
     * <h2>保留什么</h2>
     *
     * <p>按**概念名**匹配：同名概念复用原来那个对象节点，只覆盖表单管理的
     * 字段（{@code concept} / {@code type} / {@code extends} /
     * {@code requires} / {@code description}）。于是：
     *
     * <ul>
     *   <li>{@code identify_by} / {@code derived_by} 等未知字段原样保留</li>
     *   <li>表单不提交的字段不会被清空</li>
     * </ul>
     *
     * <p>表单里没有的概念 = 用户删掉了 → 从数组里移除。
     * 表单里新增的概念 → 追加在末尾。
     *
     * @throws IllegalArgumentException 概念重名
     */
    public static ObjectNode replaceConcepts(ObjectNode tree, List<ConceptView> concepts) {
        Set<String> seen = new LinkedHashSet<>();
        for (ConceptView c : concepts) {
            if (c.concept() == null || c.concept().isBlank()) {
                throw new IllegalArgumentException("概念名不能为空");
            }
            if (!seen.add(c.concept())) {
                throw new IllegalArgumentException("概念重名：" + c.concept());
            }
        }

        // 按名字索引旧节点 —— 同名概念要复用，未知字段才能留下来
        java.util.Map<String, ObjectNode> old = new java.util.LinkedHashMap<>();
        JsonNode oldArr = tree.get("ontology");
        if (oldArr != null && oldArr.isArray()) {
            for (JsonNode n : oldArr) {
                if (n.isObject()) {
                    String name = text(n, "concept");
                    if (name != null) {
                        old.putIfAbsent(name, (ObjectNode) n);
                    }
                }
            }
        }

        ArrayNode arr = JsonNodeFactory.instance.arrayNode();
        for (ConceptView c : concepts) {
            // 复用旧节点（带着它的未知字段），然后只覆盖表单管理的键
            ObjectNode node = old.get(c.concept());
            if (node == null) {
                node = JsonNodeFactory.instance.objectNode();
            }
            node.put("concept", c.concept());
            node.put("type", c.type() == null || c.type().isBlank()
                    ? "EntityType" : c.type());
            putStrings(node, "extends", c.extends_());
            // requires 这版只读不应用（ADR-0013），表单不编辑它 ——
            // 但旧节点里可能已经有，**不能删**。只有表单显式给了才覆盖。
            if (c.requires() != null && !c.requires().isEmpty()) {
                putStrings(node, "requires", c.requires());
            }
            if (c.description() == null || c.description().isBlank()) {
                node.remove("description");
            } else {
                node.put("description", c.description());
            }
            arr.add(node);
        }
        tree.set("ontology", arr);
        return tree;
    }

    private static String text(JsonNode n, String key) {
        JsonNode v = n.get(key);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static List<String> strings(JsonNode n, String key) {
        JsonNode v = n.get(key);
        if (v == null || !v.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonNode i : v) {
            if (i.isTextual()) {
                out.add(i.asText());
            }
        }
        return out;
    }

    /** 空列表时**移除键**而不是写空数组 —— 空数组在 YAML 里读起来很吵。 */
    private static void putStrings(ObjectNode node, String key, List<String> values) {
        if (values == null || values.isEmpty()) {
            node.remove(key);
            return;
        }
        ArrayNode arr = node.putArray(key);
        values.forEach(arr::add);
    }
}
