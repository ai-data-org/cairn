package com.liusongbo.cairn.spec.ossie;

import tools.jackson.databind.JsonNode;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;
import tools.jackson.dataformat.yaml.YAMLWriteFeature;


import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 语义模型文档的**保真**读写：表单编辑用。见 ADR-0021。
 *
 * <h2>为什么不能序列化 {@link OssieDocument}</h2>
 *
 * <p>与本体那边同一个问题（{@code OntologyDocumentTree}）：
 * 那个 record 只映射编译用到的字段，直接往返会丢 {@code ai_context}、
 * {@code nonportable_extensions}、{@code unique_keys}、{@code dialects} 等。
 *
 * <p>而这里还多一层风险：**概念归属就存在 {@code nonportable_extensions} 里**。
 * 丢了它，按父概念筛选会静默不展开 —— 那正是这个项目一直在防的失败模式。
 *
 * <h2>做法：以 JSON 树为基准</h2>
 *
 * <p>按**名字**复用旧节点，只覆盖表单管理的键。未知字段天然保留，
 * 不需要枚举它们 —— 枚举的做法一旦规范新增字段就会漏。
 *
 * <h2>范围</h2>
 *
 * <p>表单编辑：dataset 的 {@code name / source / primary_key / description}，
 * field 的 {@code name / expression.sql / datatype / dimension.is_time / description}，
 * metric 的 {@code name / expression.sql / datatype / owner / description}，
 * relationship 的 {@code name / from / to / from_columns / to_columns / cardinality}。
 *
 * <p>其余（{@code ai_context}、{@code unique_keys}、{@code dialects}、
 * {@code nonportable_extensions}…）原样保留，读取时列进 {@code unsupported}。
 */
public final class ModelDocumentTree {

    private static final ObjectMapper READER = YAMLMapper.builder().build();

    /**
     * 写：去掉 YAML 文档起始标记（{@code ---}）。
     *
     * <h2>为什么**不**用 {@code MINIMIZE_QUOTES}</h2>
     *
     * <p>它会改变类型：实测 {@code "123"} 被写成 {@code 123}、
     * {@code version: "0.3.0.dev0"} 丢掉引号。前者是字符串变数字 ——
     * 往返之后语义就变了。省那几个引号不值得。
     *
     * <p>代价是 {@code name: "sales"} 这类字符串也带引号，读起来吵一点。
     * 但**不改变语义**永远优先于好看。
     */
    private static final ObjectMapper WRITER = YAMLMapper.builder()
            .disable(YAMLWriteFeature.WRITE_DOC_START_MARKER)
            .build();

    private ModelDocumentTree() {
    }

    // ────────────────────────────────────────────────────────
    // 读
    // ────────────────────────────────────────────────────────

    /** 解析成树。空文档返回空对象。 */
    public static ObjectNode parse(String doc) {
        if (doc == null || doc.isBlank()) {
            return JsonNodeFactory.instance.objectNode();
        }
        JsonNode root;
        try {
            root = READER.readTree(doc);
        } catch (JacksonException e) {
            throw new IllegalArgumentException(
                    "模型文档不是合法 YAML：" + firstLine(e.getMessage()), e);
        }
        if (root == null || root.isNull() || root.isMissingNode()) {
            return JsonNodeFactory.instance.objectNode();
        }
        if (!root.isObject()) {
            throw new IllegalArgumentException("模型文档顶层必须是映射（key: value）");
        }
        return (ObjectNode) root;
    }

    private static String firstLine(String m) {
        return m == null ? "" : m.split("\n")[0];
    }

    public static String write(ObjectNode tree) {
        try {
            return WRITER.writeValueAsString(tree).replaceAll("(?m)^\\s*\n", "");
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalStateException("序列化模型文档失败：" + e.getMessage(), e);
        }
    }

    /** 表单视图：整份文档的可编辑部分。 */
    public record ModelView(
            String name,
            String description,
            List<DatasetView> datasets,
            List<MetricView> metrics,
            List<RelationshipView> relationships
    ) {
        public ModelView {
            datasets = datasets == null ? List.of() : List.copyOf(datasets);
            metrics = metrics == null ? List.of() : List.copyOf(metrics);
            relationships = relationships == null ? List.of() : List.copyOf(relationships);
        }
    }

    public record DatasetView(
            String name,
            String source,
            List<String> primaryKey,
            String description,
            List<FieldView> fields,
            /** dataset-scoped 指标。表单与顶层指标分开显示。 */
            List<MetricView> metrics
    ) {
        public DatasetView {
            primaryKey = primaryKey == null ? List.of() : List.copyOf(primaryKey);
            fields = fields == null ? List.of() : List.copyOf(fields);
            metrics = metrics == null ? List.of() : List.copyOf(metrics);
        }
    }

    /**
     * 字段。
     *
     * @param sql        {@code expression.sql}。表单只编辑可移植写法 ——
     *                   方言变体（{@code dialects}）原样保留
     * @param isTime     {@code dimension.is_time}
     * @param concept    从 {@code nonportable_extensions} 里读出的概念归属。
     *                   **表单可以显示它**，但改动走专门的概念编辑端点
     *                   （ADR-0015），不在这里改
     */
    public record FieldView(
            String name,
            String sql,
            String datatype,
            boolean isTime,
            String description,
            String concept
    ) {
    }

    /**
     * 指标。
     *
     * @param owner dataset-scoped 时所属 dataset 名；顶层指标为 null
     */
    public record MetricView(
            String name,
            String sql,
            String datatype,
            String description,
            String owner
    ) {
    }

    public record RelationshipView(
            String name,
            String from,
            String to,
            List<String> fromColumns,
            List<String> toColumns,
            /** 走 from → to 时行数如何变化。空表示模型没声明。 */
            String cardinality,
            /**
             * 这条边实现的是哪个概念上的父子层级（如 {@code Dept}）。空表示普通关系。
             *
             * <p>填了它，用户就能用 {@code IN_SUBTREE} / {@code IN_ANCESTORS}
             * 按这棵树筛选。填错不会报错 —— 但那样的「层级」展开出来是空的，
             * 所以表单里要说清「这两列必须真的是一对父子」。
             */
            String hierarchy,
            /**
             * 预先展开好的闭包表（如 {@code dw.dept_closure}）。空表示不声明 ——
             * 层级筛选走递归 CTE。
             *
             * <p>有的库根本不支持递归（实测 Doris 2.1.7）。在那样的库上，
             * 闭包表是让层级筛选能跑起来的唯一办法，所以表单必须能填它。
             */
            String closureTable
    ) {
        public RelationshipView {
            fromColumns = fromColumns == null ? List.of() : List.copyOf(fromColumns);
            toColumns = toColumns == null ? List.of() : List.copyOf(toColumns);
            hierarchy = (hierarchy == null || hierarchy.isBlank()) ? null : hierarchy.trim();
            closureTable = (closureTable == null || closureTable.isBlank())
                    ? null : closureTable.trim();
        }

        /** 兼容构造器：普通关系。 */
        public RelationshipView(String name, String from, String to,
                                List<String> fromColumns, List<String> toColumns,
                                String cardinality) {
            this(name, from, to, fromColumns, toColumns, cardinality, null, null);
        }

        /** 兼容构造器：层级边，不带闭包表。 */
        public RelationshipView(String name, String from, String to,
                                List<String> fromColumns, List<String> toColumns,
                                String cardinality, String hierarchy) {
            this(name, from, to, fromColumns, toColumns, cardinality, hierarchy, null);
        }
    }

    /** 从树里读出表单视图。未知字段不读，但**留在树里**。 */
    public static ModelView view(ObjectNode tree) {
        List<DatasetView> datasets = new ArrayList<>();
        JsonNode dsArr = tree.get("datasets");
        if (dsArr != null && dsArr.isArray()) {
            for (JsonNode ds : dsArr) {
                if (!ds.isObject()) {
                    continue;
                }
                List<FieldView> fields = new ArrayList<>();
                JsonNode fArr = ds.get("fields");
                if (fArr != null && fArr.isArray()) {
                    for (JsonNode f : fArr) {
                        if (!f.isObject()) {
                            continue;
                        }
                        fields.add(new FieldView(
                                text(f, "name"),
                                text(f.path("expression"), "sql"),
                                text(f, "datatype"),
                                bool(f.path("dimension"), "is_time"),
                                text(f, "description"),
                                conceptOf(f)));
                    }
                }
                datasets.add(new DatasetView(
                        text(ds, "name"),
                        text(ds, "source"),
                        strings(ds, "primary_key"),
                        text(ds, "description"),
                        fields,
                        readMetrics(ds.get("metrics"), text(ds, "name"))));
            }
        }
        return new ModelView(
                text(tree, "name"),
                text(tree, "description"),
                datasets,
                readMetrics(tree.get("metrics"), null),
                readRelationships(tree.get("relationships")));
    }

    private static List<MetricView> readMetrics(JsonNode arr, String owner) {
        List<MetricView> out = new ArrayList<>();
        if (arr == null || !arr.isArray()) {
            return out;
        }
        for (JsonNode m : arr) {
            if (!m.isObject()) {
                continue;
            }
            out.add(new MetricView(
                    text(m, "name"),
                    text(m.path("expression"), "sql"),
                    text(m, "datatype"),
                    text(m, "description"),
                    owner));
        }
        return out;
    }

    private static List<RelationshipView> readRelationships(JsonNode arr) {
        List<RelationshipView> out = new ArrayList<>();
        if (arr == null || !arr.isArray()) {
            return out;
        }
        for (JsonNode r : arr) {
            if (!r.isObject()) {
                continue;
            }
            out.add(new RelationshipView(
                    text(r, "name"),
                    text(r, "from"),
                    text(r, "to"),
                    strings(r, "from_columns"),
                    strings(r, "to_columns"),
                    text(r, "cardinality"),
                    hierarchyOf(r),
                    closureTableOf(r)));
        }
        return out;
    }

    /**
     * 从关系的 {@code nonportable_extensions} 里读层级声明。
     *
     * <p>与 {@code OssieLoader} 用同一套约定 —— 两处解析不一致会让
     * 「表单里看到的是 A、编译时用的是 B」，而那会是一个查不出原因的差异。
     */
    static String hierarchyOf(JsonNode relationship) {
        JsonNode exts = relationship.get("nonportable_extensions");
        if (exts == null || !exts.isArray()) {
            return null;
        }
        for (JsonNode e : exts) {
            if (!e.isObject() || !"cairn".equals(text(e, "vendor_name"))) {
                continue;
            }
            String h = text(e.path("data"), "hierarchy");
            if (h != null && !h.isBlank()) {
                return h;
            }
        }
        return null;
    }

    /**
     * 从关系的 cairn 扩展块里读闭包表名。
     *
     * <p>只读表名：列名用默认的 {@code ancestor / descendant} 是绝大多数写法。
     * 真要自定义列名，表单会把它当成「表单编辑不了的东西」原样保留
     * （{@link #replaceRelationships} 复用旧节点），不会被冲掉。
     */
    static String closureTableOf(JsonNode relationship) {
        JsonNode exts = relationship.get("nonportable_extensions");
        if (exts == null || !exts.isArray()) {
            return null;
        }
        for (JsonNode e : exts) {
            if (!e.isObject() || !"cairn".equals(text(e, "vendor_name"))) {
                continue;
            }
            JsonNode closure = e.path("data").path("closure");
            if (closure.isTextual() && !closure.asText().isBlank()) {
                return closure.asText();
            }
            if (closure.isObject()) {
                String t = text(closure, "table");
                if (t != null && !t.isBlank()) {
                    return t;
                }
            }
        }
        return null;
    }

    /**
     * 从 {@code nonportable_extensions} 里读概念归属。
     *
     * <p>与 {@code OssieLoader} 用同一套约定：
     * {@code vendor_name: cairn} 的 {@code data.concept}。
     */
    static String conceptOf(JsonNode field) {
        JsonNode exts = field.get("nonportable_extensions");
        if (exts == null || !exts.isArray()) {
            return null;
        }
        for (JsonNode e : exts) {
            if (!e.isObject() || !"cairn".equals(text(e, "vendor_name"))) {
                continue;
            }
            String c = text(e.path("data"), "concept");
            if (c != null && !c.isBlank()) {
                return c;
            }
        }
        return null;
    }

    // ────────────────────────────────────────────────────────
    // 写
    // ────────────────────────────────────────────────────────

    /**
     * 用表单视图替换文档的可编辑部分。
     *
     * <p>三件事同时做：
     * <ol>
     *   <li>dataset / field / metric / relationship 按名字复用旧节点</li>
     *   <li>表单里没有的 = 删掉</li>
     *   <li>表单里新出现的 = 追加</li>
     * </ol>
     *
     * @throws IllegalArgumentException 重名、字段缺失等表单错误
     */
    public static ObjectNode replace(ObjectNode tree, ModelView view) {
        validate(view);

        tree.put("name", view.name());
        if (view.description() == null || view.description().isBlank()) {
            tree.remove("description");
        } else {
            tree.put("description", view.description());
        }

        // datasets
        Map<String, JsonNode> oldDs = indexBy(tree.get("datasets"), "name");
        ArrayNode dsArr = JsonNodeFactory.instance.arrayNode();
        for (DatasetView d : view.datasets()) {
            ObjectNode node = reuse(oldDs.get(d.name()));
            node.put("name", d.name());
            node.put("source", d.source());
            putStrings(node, "primary_key", d.primaryKey());
            putOptional(node, "description", d.description());
            node.set("fields", replaceFields(node.get("fields"), d.fields()));
            if (!d.metrics().isEmpty()) {
                node.set("metrics", replaceMetrics(node.get("metrics"), d.metrics()));
            } else if (node.has("metrics")) {
                // 表单里没给 dataset 指标时**保留原有** —— 与 requires 同理：
                // 表单不编辑它，就不该因为「没提交」而删掉
                // （dataset 指标目前在表单里只读，见 ModelView 注释）
            }
            dsArr.add(node);
        }
        tree.set("datasets", dsArr);

        // 顶层 metrics。
        //
        // **这一版表单不编辑顶层指标**，所以 `view.metrics()` 恒为空。
        // 为空时**必须保留原有节点** —— 把它当成「用户删光了」会把模型里
        // 所有指标清空，而那是模型的核心内容。
        //
        // 测试抓到过这个：`postsWithoutSaving` 里 `metrics: []` 被写出来，
        // 例子中的 revenue / turnover 全没了。
        if (!view.metrics().isEmpty()) {
            tree.set("metrics", replaceMetrics(tree.get("metrics"), view.metrics()));
        }
        // 空列表 → 原样保留（不动 tree 里的 metrics 键）

        // relationships
        tree.set("relationships", replaceRelationships(tree.get("relationships"),
                view.relationships()));
        return tree;
    }

    private static void validate(ModelView v) {
        if (v.name() == null || v.name().isBlank()) {
            throw new IllegalArgumentException("模型名不能为空");
        }
        Set<String> dsNames = new LinkedHashSet<>();
        for (DatasetView d : v.datasets()) {
            if (d.name() == null || d.name().isBlank()) {
                throw new IllegalArgumentException("数据集名不能为空");
            }
            if (!dsNames.add(d.name())) {
                throw new IllegalArgumentException("数据集重名：" + d.name());
            }
            Set<String> fieldNames = new LinkedHashSet<>();
            for (FieldView f : d.fields()) {
                if (f.name() == null || f.name().isBlank()) {
                    throw new IllegalArgumentException("数据集「" + d.name() + "」里有字段名为空");
                }
                if (!fieldNames.add(f.name())) {
                    throw new IllegalArgumentException(
                            "数据集「" + d.name() + "」里字段重名：" + f.name());
                }
                if (f.sql() == null || f.sql().isBlank()) {
                    throw new IllegalArgumentException(
                            "字段「" + d.name() + "." + f.name() + "」缺少表达式");
                }
            }
        }
        Set<String> relNames = new LinkedHashSet<>();
        for (RelationshipView r : v.relationships()) {
            if (r.name() == null || r.name().isBlank()) {
                throw new IllegalArgumentException("关系名不能为空");
            }
            if (!relNames.add(r.name())) {
                throw new IllegalArgumentException("关系重名：" + r.name());
            }
        }
    }

    private static ArrayNode replaceFields(JsonNode oldArr, List<FieldView> fields) {
        Map<String, JsonNode> old = indexBy(oldArr, "name");
        ArrayNode arr = JsonNodeFactory.instance.arrayNode();
        for (FieldView f : fields) {
            ObjectNode node = reuse(old.get(f.name()));
            node.put("name", f.name());
            // expression：**只改 sql，保留 dialects** —— 方言变体表单不编辑
            ObjectNode expr = node.path("expression").isObject()
                    ? (ObjectNode) node.get("expression")
                    : node.putObject("expression");
            expr.put("sql", f.sql());
            putOptional(node, "datatype", f.datatype());
            putOptional(node, "description", f.description());
            // dimension.is_time：只在 true 时写。
            // 渲染规则里「is_time: false」与「不写」等价，但后者干净。
            if (f.isTime()) {
                ObjectNode dim = node.path("dimension").isObject()
                        ? (ObjectNode) node.get("dimension")
                        : node.putObject("dimension");
                dim.put("is_time", true);
            } else if (node.has("dimension") && node.get("dimension").isObject()) {
                ((ObjectNode) node.get("dimension")).remove("is_time");
                if (node.get("dimension").isEmpty()) {
                    node.remove("dimension");
                }
            }
            // 概念归属不在这里改（ADR-0015 走专门端点）——
            // 但 node 是复用的旧节点，nonportable_extensions 原样在里面
            arr.add(node);
        }
        return arr;
    }

    private static ArrayNode replaceMetrics(JsonNode oldArr, List<MetricView> metrics) {
        Map<String, JsonNode> old = indexBy(oldArr, "name");
        ArrayNode arr = JsonNodeFactory.instance.arrayNode();
        for (MetricView m : metrics) {
            ObjectNode node = reuse(old.get(m.name()));
            node.put("name", m.name());
            ObjectNode expr = node.path("expression").isObject()
                    ? (ObjectNode) node.get("expression")
                    : node.putObject("expression");
            expr.put("sql", m.sql());
            putOptional(node, "datatype", m.datatype());
            putOptional(node, "description", m.description());
            arr.add(node);
        }
        return arr;
    }

    private static ArrayNode replaceRelationships(JsonNode oldArr,
                                                  List<RelationshipView> rels) {
        Map<String, JsonNode> old = indexBy(oldArr, "name");
        ArrayNode arr = JsonNodeFactory.instance.arrayNode();
        for (RelationshipView r : rels) {
            ObjectNode node = reuse(old.get(r.name()));
            node.put("name", r.name());
            putOptional(node, "from", r.from());
            putOptional(node, "to", r.to());
            putStrings(node, "from_columns", r.fromColumns());
            putStrings(node, "to_columns", r.toColumns());
            // cardinality 为空 = 模型没声明 → **移除键**而不是写空串。
            // 空串会被当成一个未知取值，而「没有」才是真实状态（ADR-0003）。
            if (r.cardinality() == null || r.cardinality().isBlank()) {
                node.remove("cardinality");
            } else {
                node.put("cardinality", r.cardinality());
            }
            putHierarchy(node, r.hierarchy(), r.closureTable());
            arr.add(node);
        }
        return arr;
    }

    // ── 小工具 ──

    /**
     * 写层级声明与闭包表。
     *
     * <p>两者都空 → **移除整个 cairn 扩展块**（连同空的
     * nonportable_extensions），不留 {@code {vendor_name: cairn, data: {}}} 这种残渣。
     *
     * <p>为什么要清干净：扩展块里可能还有别的 cairn 键，不能整块删；
     * 而只删 {@code hierarchy} 会留下一个空 {@code data} ——
     * 读起来像是「这里配过什么但丢了」。
     */
    private static void putHierarchy(ObjectNode node, String hierarchy,
                                     String closureTable) {
        boolean clearHierarchy = hierarchy == null || hierarchy.isBlank();
        boolean clearClosure = closureTable == null || closureTable.isBlank();
        if (clearHierarchy && clearClosure) {
            removeCairnKeys(node, "hierarchy", "closure");
            return;
        }
        ObjectNode data = cairnData(node);
        // 没有层级就没有闭包表可用（加载期会拒绝）—— 只写闭包表是错的，
        // 所以在清空层级时把闭包表一起清掉，让写出去的文档能重新加载。
        if (clearHierarchy) {
            data.remove("closure");
        } else {
            data.put("hierarchy", hierarchy);
            if (clearClosure) {
                data.remove("closure");
            } else {
                keepCustomClosureColumns(data, closureTable);
            }
        }
        if (data.isEmpty()) {
            pruneCairnBlock(node);
        }
    }

    /**
     * 写闭包表声明，同时**保住自定义列名**。
     *
     * <p>表单只编辑表名。如果原文档写的是
     * {@code closure: {table: t, ancestor: anc, descendant: desc_}}，
     * 直接改写成字符串简写会把那两个列名冲掉 —— 而闭包表一旦按错的列名去查，
     * 得到的是空集，不是报错。表名没变就原样留着那个映射。
     */
    private static void keepCustomClosureColumns(ObjectNode data, String table) {
        JsonNode existing = data.get("closure");
        if (existing != null && existing.isObject()
                && table.equals(text(existing, "table"))) {
            return;
        }
        data.put("closure", table);
    }

    /**
     * 写 cairn 扩展块，返回 {@code data} 对象。
     *
     * <p>先找 {@code vendor_name: cairn} 那一项；没有就新建。已有的
     * {@code data} 里的其它键原样留着 —— 这个扩展块还会承载别的东西。
     */
    private static ObjectNode cairnData(ObjectNode node) {
        ArrayNode arr = node.get("nonportable_extensions") instanceof ArrayNode a ? a : null;
        ObjectNode block = null;
        if (arr != null) {
            for (JsonNode e : arr) {
                if (e.isObject() && "cairn".equals(text(e, "vendor_name"))) {
                    block = (ObjectNode) e;
                    break;
                }
            }
        }
        if (block == null) {
            if (arr == null) {
                arr = node.putArray("nonportable_extensions");
            }
            block = arr.addObject();
            block.put("vendor_name", "cairn");
        }
        return block.path("data").isObject()
                ? (ObjectNode) block.get("data")
                : block.putObject("data");
    }

    /**
     * 从 cairn 扩展块里删掉给定键；删空了就把整块（连同空的
     * {@code nonportable_extensions}）清掉。
     *
     * <p>要清干净的理由：扩展块里可能还有别的 cairn 键，不能整块删；
     * 而留下一个空 {@code data} 读起来像「这里配过什么但丢了」。
     */
    private static void removeCairnKeys(ObjectNode node, String... keys) {
        if (!(node.get("nonportable_extensions") instanceof ArrayNode arr)) {
            return;
        }
        ObjectNode block = null;
        for (JsonNode e : arr) {
            if (e.isObject() && "cairn".equals(text(e, "vendor_name"))) {
                block = (ObjectNode) e;
                break;
            }
        }
        if (block == null) {
            return;
        }
        if (block.path("data").isObject()) {
            ObjectNode data = (ObjectNode) block.get("data");
            for (String k : keys) {
                data.remove(k);
            }
        }
        pruneCairnBlock(node);
    }

    /** {@code data} 空了就删 cairn 块；块空了就删整个数组。 */
    private static void pruneCairnBlock(ObjectNode node) {
        if (!(node.get("nonportable_extensions") instanceof ArrayNode arr)) {
            return;
        }
        for (int i = 0; i < arr.size(); i++) {
            JsonNode e = arr.get(i);
            if (!e.isObject() || !"cairn".equals(text(e, "vendor_name"))) {
                continue;
            }
            ObjectNode block = (ObjectNode) e;
            if (block.path("data").isObject() && block.get("data").isEmpty()) {
                block.remove("data");
            }
            if (block.isEmpty() || (block.size() == 1 && block.has("vendor_name"))) {
                // ArrayNode.remove 按**下标**删，不按节点身份 —— 传节点会
                // 被当成「删第几个」，而 ObjectNode 转不成 int，编译就过不去。
                arr.remove(i);
            }
            break;
        }
        if (arr.isEmpty()) {
            node.remove("nonportable_extensions");
        }
    }

    private static Map<String, JsonNode> indexBy(JsonNode arr, String key) {
        Map<String, JsonNode> out = new LinkedHashMap<>();
        if (arr == null || !arr.isArray()) {
            return out;
        }
        for (JsonNode n : arr) {
            String k = text(n, key);
            if (k != null) {
                out.putIfAbsent(k, n);
            }
        }
        return out;
    }

    /** 复用旧节点的副本 —— 未知字段带着，同时不影响原树。 */
    private static ObjectNode reuse(JsonNode old) {
        if (old != null && old.isObject()) {
            return ((ObjectNode) old).deepCopy();
        }
        return JsonNodeFactory.instance.objectNode();
    }

    private static String text(JsonNode n, String key) {
        if (n == null || !n.isObject()) {
            return null;
        }
        JsonNode v = n.get(key);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static boolean bool(JsonNode n, String key) {
        if (n == null || !n.isObject()) {
            return false;
        }
        JsonNode v = n.get(key);
        return v != null && v.asBoolean(false);
    }

    private static List<String> strings(JsonNode n, String key) {
        if (n == null || !n.isObject()) {
            return List.of();
        }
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

    private static void putStrings(ObjectNode node, String key, List<String> vals) {
        if (vals == null || vals.isEmpty()) {
            node.remove(key);
            return;
        }
        ArrayNode arr = node.putArray(key);
        vals.forEach(arr::add);
    }

    private static void putOptional(ObjectNode node, String key, String val) {
        if (val == null || val.isBlank()) {
            node.remove(key);
        } else {
            node.put(key, val);
        }
    }
}
