package com.liusongbo.cairn.web.config;

import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 概念归属的「外科手术式」文本编辑。见 ADR-0015。
 *
 * <h2>为什么不重新序列化</h2>
 *
 * <p>模型文档是人写的配置，里面的注释承载决策理由。重新序列化会
 * 把它们抹掉 —— 用户下次打开看到的是「被格式化过、注释没了」的文档，
 * 而他不知道发生过什么。
 *
 * <p>所以：用 SnakeYAML 拿节点位置，**只改目标片段**，其余字节原样保留。
 *
 * <h2>范围刻意窄</h2>
 *
 * <p>只做「设置/清除某个字段的概念归属」这一种编辑。
 * 不做通用 YAML 编辑器 —— 那是另一个产品。
 */
public final class ConceptEditor {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(ConceptEditor.class);

    private ConceptEditor() {
    }

    /**
     * 一次编辑意图。
     *
     * @param dataset  数据集名
     * @param field    字段名
     * @param concept  要设的概念名。**null 表示清除**
     */
    public record Change(String dataset, String field, String concept) {
        public Change {
            if (dataset == null || dataset.isBlank() || field == null || field.isBlank()) {
                throw new IllegalArgumentException("dataset 与 field 不能为空");
            }
        }

        public boolean clears() {
            return concept == null || concept.isBlank();
        }
    }

    /**
     * 编辑一个字段在文档里的位置。
     *
     * <p>实测 SnakeYAML 的位置语义（块序列里的映射）：
     * <pre>
     *   - name: dept
     *     expression: {sql: dept_cd}
     *     datatype: String
     *   - name: amount     ← blockEnd 指到这里之前
     * </pre>
     *
     * <ul>
     *   <li>{@code start.index} 指向 {@code name} 的 n（不是 {@code -}）</li>
     *   <li>{@code start.column} = 键所在列（上面是 8）</li>
     *   <li>{@code end.index} 指向下一个 {@code -} 之前的空白</li>
     * </ul>
     *
     * <p><b>插入要用最后一个值的 {@code end}，不是 {@code blockEnd}。</b>
     * {@code blockEnd} 落在「下一个条目的缩进」上，在那里插会把
     * 下一个 {@code - name:} 吞进当前块 —— 报 "sequence entries are not
     * allowed here"。
     *
     * @param insertAt 插入位置：最后一个值的结束偏移
     * @param blockEnd 块结束偏移（用于清除时定位）
     * @param indent   键所在列
     */
    private record FieldSpan(int insertAt, int blockEnd, int indent, Node node) {
    }

    /**
     * 应用一组改动。
     *
     * @param doc     原始文档
     * @param changes 改动列表
     * @return 改好的文档。**没有实际改动时返回原字符串（同一个对象）**
     * @throws IllegalArgumentException 文档解析不了、字段找不到、
     *                                  或格式不支持（流式序列）
     */
    public static String apply(String doc, List<Change> changes) {
        if (changes == null || changes.isEmpty()) {
            return doc;
        }

        Node root;
        try {
            root = new Yaml().compose(new StringReader(doc));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("文档解析失败：" + e.getMessage(), e);
        }
        if (!(root instanceof MappingNode m)) {
            throw new IllegalArgumentException("文档顶层不是映射");
        }

        // 先定位所有要改的字段
        List<SpanEdit> edits = new ArrayList<>();
        for (Change c : changes) {
            FieldSpan span = locate(m, c);
            if (span == null) {
                throw new IllegalArgumentException(
                        "找不到字段 " + c.dataset() + "." + c.field());
            }
            edits.add(spanEdit(doc, span, c));
        }
        if (edits.isEmpty()) {
            return doc;
        }

        /*
         * **从后往前改。** 多个改动同时做时，从前往后改会让后面的偏移
         * 全部失效 —— 先改的插入/删除改变了文本长度。
         */
        edits.sort(Comparator.comparingInt((SpanEdit e) -> e.at()).reversed());

        StringBuilder sb = new StringBuilder(doc);
        for (SpanEdit e : edits) {
            sb.replace(e.at(), e.until(), e.replacement());
        }
        return sb.toString();
    }

    /** 一处替换：把 [at, until) 换成 replacement。 */
    private record SpanEdit(int at, int until, String replacement) {
    }

    /**
     * 定位 dataset 里某个字段的映射块。
     *
     * <p>路径：datasets[] → (name == dataset) → fields[] → (name == field)
     */
    private static FieldSpan locate(MappingNode root, Change change) {
        Node datasets = child(root, "datasets");
        if (!(datasets instanceof SequenceNode dsSeq)) {
            return null;
        }
        for (Node ds : dsSeq.getValue()) {
            if (!(ds instanceof MappingNode dsMap)) {
                continue;
            }
            if (!change.dataset().equals(scalar(dsMap, "name"))) {
                continue;
            }
            Node fields = child(dsMap, "fields");
            if (!(fields instanceof SequenceNode fSeq)) {
                return null;
            }
            for (Node f : fSeq.getValue()) {
                if (!(f instanceof MappingNode fMap)) {
                    continue;
                }
                if (!change.field().equals(scalar(fMap, "name"))) {
                    continue;
                }
                Mark start = fMap.getStartMark();
                Mark end = fMap.getEndMark();
                if (start == null || end == null) {
                    return null;
                }
                // 插入点：最后一个值的结束位置。
                // 用 blockEnd 的话会落在下一个条目的缩进上，把下一个字段吞进来。
                int insertAt = lastValueEnd(fMap);
                return new FieldSpan(insertAt, end.getIndex(),
                        indentOfNameLine(fMap), fMap);
            }
        }
        return null;
    }

    /**
     * 映射里某个键的**值**内部的最后一个标量 end。
     *
     * <p>用于替换一个嵌套块：终点不能是该块的 {@code endMark}
     * （它落在下一个同级键的缩进前），必须落在最后一个标量值的结尾 ——
     * 否则替换会把下一个键连同它的换行一起吞掉，
     * 产出 {@code data: {concept: X}- name: amount} 这种坏 YAML。
     *
     * @return 找不到时返回 -1
     */
    private static int lastValueEnd(MappingNode parent, String key) {
        Node v = child(parent, key);
        if (v == null) {
            return -1;
        }
        return deepestEnd(v);
    }

    /**
     * 按缩进找块的范围：从 {@code keyStart} 那一行开始，
     * 到第一条「缩进 ≤ 键缩进 且非空非注释」的行为止。
     *
     * <p>返回**不含**那个终止行的偏移 —— 替换时终止行要原样保留。
     */
    private static int blockEndByIndent(String doc, int keyStart, int keyIndent) {
        int i = doc.indexOf('\n', keyStart);
        if (i < 0) {
            return doc.length();
        }
        i++;
        while (i < doc.length()) {
            int lineEnd = doc.indexOf('\n', i);
            if (lineEnd < 0) {
                lineEnd = doc.length();
            }
            String line = doc.substring(i, lineEnd);
            String stripped = line.strip();
            if (!stripped.isEmpty() && !stripped.startsWith("#")) {
                int ind = line.length() - line.stripLeading().length();
                if (ind <= keyIndent) {
                    // 终止行不属于本块。返回它**前一个字符**（换行）的位置 ——
                    // 块的范围要含自己的尾随换行，否则替换后新块的结尾
                    // 会与下一行粘在一起（`String- name: amount`）。
                    return i > 0 ? i - 1 : 0;
                }
            }
            i = lineEnd + 1;
        }
        return doc.length();
    }

    /**
     * 一个节点内容的结束位置 —— **不含**块节点的结束标记。
     *
     * <p>为什么要区分：流式映射 {@code {concept: Dept}} 里，
     * 递归到标量 {@code Dept} 得到的 end 在 {@code }} **之前** ——
     * 若直接用它做替换终点，原文的 {@code }} 会留下来，
     * 而新块自己也带 {@code }}，结果是 {@code {concept: X}}}。
     *
     * <p>所以：容器节点递归到最内层；但如果节点本身有 endMark 且
     * 比内层的更靠后（说明它有结束符如 {@code }} 或 {@code ]}），
     * 就用它自己的。
     */
    private static int deepestEnd(Node n) {
        int own = n.getEndMark() == null ? -1 : n.getEndMark().getIndex();

        if (n instanceof MappingNode m) {
            int inner = -1;
            for (NodeTuple t : m.getValue()) {
                int e = deepestEnd(t.getValueNode());
                if (e > inner) {
                    inner = e;
                }
            }
            // 自己的 end 更靠后 → 说明有 `}` 之类的结束符，用它
            return Math.max(inner, own);
        }
        if (n instanceof SequenceNode s) {
            int inner = -1;
            for (Node item : s.getValue()) {
                int e = deepestEnd(item);
                if (e > inner) {
                    inner = e;
                }
            }
            return Math.max(inner, own);
        }
        return own;
    }

    /** 字段映射里最后一个值的结束偏移 —— 插入新键就插在那里。 */
    private static int lastValueEnd(MappingNode fieldMap) {
        int max = -1;
        for (NodeTuple t : fieldMap.getValue()) {
            Mark m = t.getValueNode().getEndMark();
            if (m != null && m.getIndex() > max) {
                max = m.getIndex();
            }
        }
        return max >= 0 ? max : fieldMap.getEndMark().getIndex();
    }

    /**
     * 算这个字段**键**的缩进列。
     *
     * <p>要的是 `name:` 里 `n` 所在列，不是 `name` 这个**值**的列。
     *
     * <p>之前用的是 `name` 值节点的 column —— 那多算了 `name: ` 的宽度
     * （6 个字符），于是插入的块比同级键深 6 格，YAML 解析出来就成了
     * 「name 的一个嵌套字段」而不是同级字段。
     *
     * <p>实测：字段块的 `- ` 在 column 6，键 `name` 也在 column 6
     * （块序列的键与 `-` 对齐）。所以直接用 key node 的 column。
     */
    private static int indentOfNameLine(MappingNode fieldMap) {
        for (NodeTuple t : fieldMap.getValue()) {
            if (t.getKeyNode() instanceof ScalarNode k && "name".equals(k.getValue())
                    && k.getStartMark() != null) {
                return k.getStartMark().getColumn();
            }
        }
        return fieldMap.getStartMark() == null ? 0 : fieldMap.getStartMark().getColumn();
    }

    /**
     * 生成一处编辑。
     *
     * <p>两种形态：
     * <ul>
     *   <li>已有 cairn 扩展 → 替换那一整项（或整块，如果只有它）</li>
     *   <li>没有 → 在字段块末尾插入新块</li>
     * </ul>
     */
    private static SpanEdit spanEdit(String doc, FieldSpan span, Change change) {
        Node existing = child((MappingNode) span.node(), "nonportable_extensions");

        if (change.clears()) {
            if (existing == null) {
                // 本来就没有 — 无需改动。用零长度替换表示「什么都不做」
                return new SpanEdit(span.blockEnd(), span.blockEnd(), "");
            }
            return removeCairnExtension(doc, span, existing);
        }

        if (existing != null) {
            /*
             * 替换已有的 cairn 块：从 `nonportable_extensions:` 那一行开始，
             * 到「下一个同级键之前」结束。
             *
             * **用文本扫描而不是节点位置** —— 试过用 endMark，
             * 但它包含尾随换行，替换时会把下一个 `- name: amount` 吞掉；
             * 用 deepestEnd 又会留下多余的 `}`。两种都产出坏 YAML。
             *
             * 文本扫描的规则简单可控：块的范围 = 从 key 行开始，
             * 到第一条「缩进 ≤ key 缩进 且非空非注释」的行为止。
             */
            int keyStart = keyStartOf(doc, span, "nonportable_extensions");
            if (keyStart < 0) {
                return insertBlock(span, change);
            }
            int blockEndExclusive = blockEndByIndent(doc, keyStart, span.indent());
            String indent = " ".repeat(span.indent());
            return new SpanEdit(keyStart, blockEndExclusive,
                    extensionBlock(indent, change.concept()));
        }

        return insertBlock(span, change);
    }

    /**
     * 在字段块末尾插入 nonportable_extensions。
     *
     * <p>插入点要在**最后一个标量的行尾之后**，而不是节点结束偏移处。
     * 节点结束偏移常常落在行尾换行之前，直接插会把这个换行吞掉 ——
     * 表现是下一个 `- name: amount` 被接到块里面。
     */
    private static SpanEdit insertBlock(FieldSpan span, Change change) {
        String indent = " ".repeat(span.indent());
        String block = "\n" + extensionBlock(indent, change.concept());
        // 插在最后一个值之后，不是 blockEnd —— 见 FieldSpan 的说明
        return new SpanEdit(span.insertAt(), span.insertAt(), block);
    }

    /**
     * 生成 nonportable_extensions 块。
     *
     * <p>格式与 Ossie 的约定一致：
     * <pre>
     *   nonportable_extensions:
     *     - vendor_name: cairn
     *       data: {concept: Dept}
     * </pre>
     */
    private static String extensionBlock(String indent, String concept) {
        // concept 名必须是合法标识符。
        //
        // **清洗而不是转义**：把非法字符删掉会得到 `Depteviltrue` 这种
        // 既不是原名也不是拒绝的中间态 —— 用户看到的不是他填的东西，
        // 而且没有任何提示。直接拒绝，让调用方知道名字不对。
        if (concept != null && !concept.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new IllegalArgumentException(
                    "概念名必须是标识符（字母或下划线开头，只含字母数字下划线）：" + concept);
        }
        // 末尾带换行：替换时会吃掉原文的尾随换行，所以自己补回来
        return indent + "nonportable_extensions:\n"
                + indent + "  - vendor_name: cairn\n"
                + indent + "    data: {concept: " + concept + "}\n";
    }

    /** 清除：删掉 cairn 那一项。只剩它时删整块。 */
    /**
     * 清除：把整个 nonportable_extensions 块删掉。
     *
     * <p>与替换用同一套缩进扫描 —— 节点位置那条路试过两种取法都不行
     * （endMark 含换行会吞掉下一个键，deepestEnd 会少删 `}`）。
     *
     * <p>删除时**要把块自己的尾随换行一起删**，否则会留下
     * {@code datatype: String- name: amount} 这种粘连 ——
     * 因为块的范围是从 key 行前一个缩进开始算的。
     */
    private static SpanEdit removeCairnExtension(String doc, FieldSpan span, Node existing) {
        int keyStart = keyStartOf(doc, span, "nonportable_extensions");
        if (keyStart < 0) {
            return new SpanEdit(span.blockEnd(), span.blockEnd(), "");
        }
        /*
         * 起点是 keyStart 本身（行首，已退过缩进），**不要再退一格** ——
         * 退的话会把上一行末尾的换行也删掉，表现是
         * `datatype: String- name: amount` 这种粘连。
         *
         * 终点是终止行前的那个换行 + 1（连换行一起删）。
         */
        int from = keyStart;
        // blockEndByIndent 返回终止行前一个字符（换行）的位置；
        // 删除要连那个换行一起去掉
        int to = blockEndByIndent(doc, keyStart, span.indent());
        if (to < doc.length() && doc.charAt(to) == '\n') {
            to++;
        }
        if (existing instanceof SequenceNode seq && seq.getValue().size() > 1) {
            // 多项：整块都删。逐项删除需要更细的定位，而模型里这块很少有多项
            log.warn("清除概念时 nonportable_extensions 有多项，会一并删除");
        }
        return new SpanEdit(from, to, "");
    }

    /**
     * 找某个键在文档里的起始偏移。
     *
     * <p>SnakeYAML 给的是**值节点**的位置，键的位置要往前找。
     * 从值节点往前扫到行首，那一段就是 `key:` 所在行。
     */
    private static int keyStartOf(String doc, FieldSpan span, String key) {
        MappingNode map = (MappingNode) span.node();
        for (NodeTuple t : map.getValue()) {
            if (t.getKeyNode() instanceof ScalarNode k && key.equals(k.getValue())) {
                Mark km = k.getStartMark();
                if (km == null) {
                    return -1;
                }
                int idx = km.getIndex();
                // 往前退到行首，去掉缩进 —— 保留缩进的话替换会多一层空格
                while (idx > 0 && doc.charAt(idx - 1) == ' ') {
                    idx--;
                }
                return idx;
            }
        }
        return -1;
    }

    private static Node child(MappingNode map, String key) {
        for (NodeTuple t : map.getValue()) {
            if (t.getKeyNode() instanceof ScalarNode k && key.equals(k.getValue())) {
                return t.getValueNode();
            }
        }
        return null;
    }

    private static String scalar(MappingNode map, String key) {
        Node n = child(map, key);
        return n instanceof ScalarNode s ? s.getValue() : null;
    }
}
