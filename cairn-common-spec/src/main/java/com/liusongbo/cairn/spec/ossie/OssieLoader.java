package com.liusongbo.cairn.spec.ossie;

import com.liusongbo.cairn.spec.model.Cardinality;
import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.ExpressionInspector;
import com.liusongbo.cairn.spec.model.Field;
import com.liusongbo.cairn.spec.model.Metric;
import com.liusongbo.cairn.spec.model.Relationship;
import com.liusongbo.cairn.spec.model.SemanticModel;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.yaml.YAMLFactory;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 把 Ossie 文档加载成可编译的 {@link SemanticModel}。
 *
 * <h2>这个类是整个项目里唯一同时理解两套类型的地方</h2>
 *
 * <p>左边是 Ossie 的交换格式(宽松、有默认值),右边是内部编译模型(严格、缺信息就拒绝)。
 * 分歧都在这里显式处理,而不是散落在下游。
 *
 * <h2>三处刻意的「比规范更严格」</h2>
 *
 * <ol>
 *   <li><b>缺 cardinality 记为 UNKNOWN,而不是默认 ManyToOne。</b>
 *       见 ADR-0003。规范说它是 informational、默认多对一;
 *       我们要把它当正确性前提,而「没写」不能证明「不会放大」。</li>
 *   <li><b>不认识的 cardinality 取值记为 UNKNOWN,而不是加载失败。</b>
 *       一条边看不懂,不该让整个模型不可用 —— 只让依赖它的查询失败。</li>
 *   <li><b>数据集类型按「有没有指标」推断。</b>Ossie 没有 FACT/DIMENSION 之分;
 *       我们在加载时推一次并记下,后续规划不必反复推。</li>
 * </ol>
 */
public final class OssieLoader {

    private static final ObjectMapper YAML = YAMLMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private OssieLoader() {
    }

    /** 从类路径资源加载。 */
    public static SemanticModel loadResource(String resource) throws IOException {
        try (InputStream in = OssieLoader.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException("找不到资源:" + resource);
            }
            return load(in, resource);
        }
    }

    /**
     * 从文件加载。按扩展名选解析器:`.json` 走 JSON,其余走 YAML。
     *
     * <p>不靠「先试 YAML 再试 JSON」—— YAML 解析器会接受大部分 JSON,
     * 于是 JSON 语法错误会被包装成 YAML 的怪异报错,极难排查。
     */
    public static SemanticModel load(Path file) throws IOException {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        ObjectMapper mapper = name.endsWith(".json") ? JSON : YAML;
        try (InputStream in = Files.newInputStream(file)) {
            return load(in, mapper, file.toString());
        }
    }

    /** 从输入流加载,自动识别 YAML / JSON。 */
    public static SemanticModel load(InputStream in, String origin) throws IOException {
        // 先解析成 OssieDocument,不猜格式:两种 mapper 都接受 YAML 与 JSON 的超集,
        // 但报错信息不同。这里按 origin 选,保证报错指向正确的语法。
        ObjectMapper mapper = origin != null && origin.toLowerCase(Locale.ROOT).endsWith(".json")
                ? JSON : YAML;
        return load(in, mapper, origin);
    }

    private static SemanticModel load(InputStream in, ObjectMapper mapper, String origin)
            throws IOException {
        OssieDocument doc;
        try {
            doc = mapper.readValue(in, OssieDocument.class);
        } catch (JacksonException e) {
            throw new OssieLoadException("解析失败 [" + origin + "]: " + e.getMessage(), e);
        }
        return toModel(doc, origin);
    }

    /** 纯函数形式:文档 → 模型。便于测试,不必碰文件系统。 */
    public static SemanticModel toModel(OssieDocument doc, String origin) {
        String where = origin == null ? "<memory>" : origin;

        if (doc.version() == null) {
            throw new OssieLoadException("[" + where + "] 缺少 version");
        }
        if (!doc.versionSupported()) {
            // 版本不符时**拒绝**,而不是尽力解释 —— 字段语义可能已经变了
            throw new OssieLoadException(
                    "[" + where + "] 不支持的 Ossie 版本:" + doc.version()
                            + "(本实现支持 " + OssieDocument.SUPPORTED_VERSION_PREFIX + "x)");
        }
        if (doc.datasets() == null || doc.datasets().isEmpty()) {
            throw new OssieLoadException("[" + where + "] datasets 不能为空");
        }

        List<Dataset> datasets = new ArrayList<>();
        List<Metric> metrics = new ArrayList<>();

        for (OssieDocument.OssieDataset d : doc.datasets()) {
            List<Field> fields = new ArrayList<>();
            for (OssieDocument.OssieField f : nullSafe(d.fields())) {
                fields.add(toField(f, d.name(), where));
            }

            List<OssieDocument.OssieMetric> dsMetrics = nullSafe(d.metrics());
            Dataset.DatasetKind kind = inferKind(d.name(), dsMetrics, nullSafe(doc.metrics()));

            datasets.add(new Dataset(
                    d.name(), d.source(), fields,
                    d.primaryKey() == null ? List.of() : d.primaryKey(),
                    kind, d.description()));

            // dataset-scoped 指标:owner 指向自己
            for (OssieDocument.OssieMetric m : dsMetrics) {
                metrics.add(toMetric(m, d.name(), where));
            }
        }

        // model-scoped 指标:owner 为 null,表达式可跨 dataset
        for (OssieDocument.OssieMetric m : nullSafe(doc.metrics())) {
            metrics.add(toMetric(m, null, where));
        }

        List<Relationship> relationships = new ArrayList<>();
        for (OssieDocument.OssieRelationship r : nullSafe(doc.relationships())) {
            relationships.add(toRelationship(r, where));
        }

        try {
            return new SemanticModel(doc.name(), datasets, metrics, relationships);
        } catch (IllegalArgumentException e) {
            // SemanticModel 的构造校验负责引用完整性。把它的异常包成带来源的加载异常,
            // 否则用户只看到「dataset 重名:orders」却不知道是哪个文件出的问题。
            throw new OssieLoadException("[" + where + "] " + e.getMessage(), e);
        }
    }

    /**
     * 推断数据集角色。
     *
     * <h2>为什么只看「聚合函数里的引用」</h2>
     *
     * <p>model-scoped 指标的表达式同时会引用事实表和维度表。例如
     * {@code SUM(store_sales.ss_ext_sales_price) / COUNT(DISTINCT customer.c_customer_sk)}
     * 里,{@code store_sales} 是被聚合的来源,{@code customer} 只是参与去重计数。
     * 两者都是「事实表」显然不对。
     *
     * <p>判断标准:{@code dataset.field} 是否出现在一个聚合函数的括号内。
     * 是 → 这个 dataset 提供了被聚合的 measure → 事实表。
     *
     * <p>这是文本启发式,不是语义分析。选它的理由是误判方向可控:
     * 认错一个事实表只会让分治聚合更保守(多走一次 CTE),不会产出错数字。
     * 真实的角色应当由模型作者通过 {@code nonportable_extensions} 显式声明,
     * 那是 M1 之后的事。
     */
    private static Dataset.DatasetKind inferKind(
            String datasetName,
            List<OssieDocument.OssieMetric> ownMetrics,
            List<OssieDocument.OssieMetric> modelMetrics) {
        if (!ownMetrics.isEmpty()) {
            return Dataset.DatasetKind.FACT;
        }
        String qualifiedPrefix = datasetName + ".";
        for (OssieDocument.OssieMetric m : modelMetrics) {
            String sql = m.expression() == null ? null : m.expression().sql();
            if (ExpressionInspector.appearsInsideAggregate(sql, qualifiedPrefix)) {
                return Dataset.DatasetKind.FACT;
            }
        }
        return Dataset.DatasetKind.DIMENSION;
    }

    private static Field toField(OssieDocument.OssieField f, String datasetName, String where) {        if (f.name() == null || f.name().isBlank()) {
            throw new OssieLoadException("[" + where + "] dataset「" + datasetName + "」有字段缺 name");
        }
        if (f.expression() == null || f.expression().sql() == null) {
            // Ossie 要求字段必须有 expression。缺了就无法渲染,不能靠 name 兜底 ——
            // name 是逻辑名,物理列名可能在 expression 里。
            throw new OssieLoadException(
                    "[" + where + "] 字段「" + datasetName + "." + f.name() + "」缺 expression.sql");
        }
        boolean isTime = f.dimension() != null && Boolean.TRUE.equals(f.dimension().isTime());
        return new Field(
                f.name(),
                f.expression().sql(),
                isTime,
                toLogicalType(f.datatype()),
                f.description(),
                conceptOf(f));
    }

    /**
     * 从 {@code nonportable_extensions} 里取 Cairn 的概念归属。
     *
     * <p>约定：
     * <pre>
     *   nonportable_extensions:
     *     - vendor_name: cairn
     *       data:
     *         concept: Dept
     * </pre>
     *
     * <p>用扩展而不是 core 字段：改了 core 会让别的工具读不懂这份模型（ADR-0013）。
     */
    @SuppressWarnings("unchecked")
    private static String conceptOf(OssieDocument.OssieField f) {
        if (f.nonportableExtensions() == null) {
            return null;
        }
        for (Object ext : f.nonportableExtensions()) {
            if (!(ext instanceof java.util.Map<?, ?> m)) {
                continue;
            }
            if (!"cairn".equals(m.get("vendor_name"))) {
                continue;
            }
            Object data = m.get("data");
            if (data instanceof java.util.Map<?, ?> d && d.get("concept") instanceof String c) {
                return c;
            }
        }
        return null;
    }

    private static Metric toMetric(OssieDocument.OssieMetric m, String owner, String where) {
        if (m.name() == null || m.name().isBlank()) {
            throw new OssieLoadException("[" + where + "] 有指标缺 name");
        }
        if (m.expression() == null || m.expression().sql() == null) {
            throw new OssieLoadException("[" + where + "] 指标「" + m.name() + "」缺 expression.sql");
        }
        // Ossie 没有「可加性」概念，Cairn 用扩展块声明：
        //
        //   nonportable_extensions:
        //     - vendor_name: cairn
        //       data: {additive: false}
        //
        // 默认 true：绝大多数指标是 SUM/COUNT。但**这个默认值不能当成证据**——
        // 分治聚合前 Planner 会再判一次（见 NON_ADDITIVE_MEASURE），
        // 而 COUNT DISTINCT / MEDIAN 这类表达式也会被 ExpressionInspector 认出来。
        return new Metric(
                m.name(), owner, m.expression().sql(),
                toLogicalType(m.datatype()), additiveOf(m), m.description());
    }

    /**
     * 指标可加性的声明。没声明就是 {@code true}。
     *
     * <p>**为什么要有这条通道**：分治聚合的正确性建立在「可加」上。
     * 如果引擎里写死 true，那「这个指标可加」就永远无法被否定，
     * 证据包里的 additive 判定也就永远为真 —— 一条恒真的判定不是证据。
     */
    private static boolean additiveOf(OssieDocument.OssieMetric m) {
        Object raw = cairnData(m.nonportableExtensions(), "additive");
        if (raw instanceof Boolean b) {
            return b;
        }
        if (raw instanceof String str) {
            String t = str.trim();
            if (t.equalsIgnoreCase("true")) {
                return true;
            }
            if (t.equalsIgnoreCase("false")) {
                return false;
            }
            throw new OssieLoadException("指标「" + m.name()
                    + "」的 additive 只能是 true / false，现在是：" + str);
        }
        if (raw != null) {
            throw new OssieLoadException("指标「" + m.name()
                    + "」的 additive 只能是 true / false，现在是：" + raw);
        }
        return true;
    }

    private static Relationship toRelationship(OssieDocument.OssieRelationship r, String where) {
        return new Relationship(
                r.name(), r.from(), r.to(),
                nullSafe(r.fromColumns()), nullSafe(r.toColumns()),
                toCardinality(r.cardinality(), r.name(), where),
                hierarchyOf(r),
                closureOf(r, where));
    }

    /**
     * 关系上的闭包表声明。
     *
     * <pre>
     *   nonportable_extensions:
     *     - vendor_name: cairn
     *       data:
     *         hierarchy: Dept
     *         closure:
     *           table: dw.dept_closure
     *           ancestor: ancestor        # 可省略，默认 ancestor
     *           descendant: descendant    # 可省略，默认 descendant
     * </pre>
     *
     * <p>{@code closure} 也可以只写表名（{@code closure: dw.dept_closure}）——
     * 列名是约定俗成的，省掉它能让模型短一行。
     */
    private static com.liusongbo.cairn.spec.model.ClosureTable closureOf(
            OssieDocument.OssieRelationship r, String where) {
        Object raw = cairnData(r, "closure");
        if (raw == null) {
            return null;
        }
        try {
            if (raw instanceof String s) {
                return com.liusongbo.cairn.spec.model.ClosureTable.of(s);
            }
            if (raw instanceof java.util.Map<?, ?> m) {
                Object table = m.get("table");
                if (!(table instanceof String t) || t.isBlank()) {
                    throw new IllegalArgumentException(
                            "closure 缺 table（闭包表的物理来源，如 dw.dept_closure）");
                }
                return new com.liusongbo.cairn.spec.model.ClosureTable(
                        t,
                        m.get("ancestor") instanceof String a ? a : null,
                        m.get("descendant") instanceof String d ? d : null);
            }
            throw new IllegalArgumentException(
                    "closure 应当是一个表名字符串，或 {table, ancestor, descendant} 映射");
        } catch (IllegalArgumentException e) {
            throw new OssieLoadException(
                    "[" + where + "] 关系「" + r.name() + "」的闭包表声明有误：" + e.getMessage(), e);
        }
    }

    /**
     * 从关系的 {@code nonportable_extensions} 里取 cairn 扩展块里的一个键。
     *
     * <p>层级与闭包表共用同一块 —— 分成两个遍历函数会让「同一份文档里
     * 两个读取路径的约定不一致」成为可能。
     */
    private static Object cairnData(OssieDocument.OssieRelationship r, String key) {
        return cairnData(r.nonportableExtensions(), key);
    }

    /**
     * 从任意一组 {@code nonportable_extensions} 里读 cairn 扩展块的某个键。
     *
     * <p>关系上有层级 / 闭包表，指标上有可加性 —— 约定是同一套
     * （{@code vendor_name: cairn} + {@code data}），读取也该只有一份实现。
     * 两处各写一遍，迟早会有一处对不上，而那种差异查起来极费劲。
     */
    private static Object cairnData(java.util.List<Object> extensions, String key) {
        if (extensions == null) {
            return null;
        }
        for (Object ext : extensions) {
            if (!(ext instanceof java.util.Map<?, ?> m)) {
                continue;
            }
            if (!"cairn".equals(m.get("vendor_name"))) {
                continue;
            }
            Object data = m.get("data");
            if (data instanceof java.util.Map<?, ?> d && d.containsKey(key)) {
                return d.get(key);
            }
        }
        return null;
    }

    /**
     * 关系上的层级声明。
     *
     * <pre>
     *   nonportable_extensions:
     *     - vendor_name: cairn
     *       data:
     *         hierarchy: Dept
     * </pre>
     *
     * <p>与字段的概念归属用同一套约定（{@code vendor_name: cairn} + {@code data}），
     * 不是因为复用省事，而是因为**同一份文档里两个厂商扩展块格式不一致**
     * 会让人以为其中一个写错了。
     */
    private static String hierarchyOf(OssieDocument.OssieRelationship r) {
        Object h = cairnData(r, "hierarchy");
        return h instanceof String s ? s : null;
    }

    /**
     * Ossie cardinality 字符串 → 内部枚举。
     *
     * <p>三处刻意的处理:
     * <ul>
     *   <li>{@code null}(文档没写)→ {@link Cardinality#UNKNOWN},不是 ManyToOne</li>
     *   <li>不认识的取值 → UNKNOWN,而不是抛异常</li>
     *   <li>大小写不敏感匹配,因为规范里的枚举值是 PascalCase,而 YAML 作者可能写 camelCase</li>
     * </ul>
     */
    static Cardinality toCardinality(String raw, String relationshipName, String where) {
        if (raw == null || raw.isBlank()) {
            return Cardinality.UNKNOWN;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "manytoone", "many_to_one" -> Cardinality.MANY_TO_ONE;
            case "onetomany", "one_to_many" -> Cardinality.ONE_TO_MANY;
            case "onetoone", "one_to_one" -> Cardinality.ONE_TO_ONE;
            default -> Cardinality.UNKNOWN;
        };
    }

    private static Field.LogicalType toLogicalType(String datatype) {
        if (datatype == null || datatype.isBlank()) {
            return Field.LogicalType.UNKNOWN;
        }
        return switch (datatype.trim().toLowerCase(Locale.ROOT)) {
            case "integer" -> Field.LogicalType.INTEGER;
            case "decimal" -> Field.LogicalType.DECIMAL;
            case "float" -> Field.LogicalType.FLOAT;
            case "boolean" -> Field.LogicalType.BOOLEAN;
            case "string" -> Field.LogicalType.STRING;
            case "date" -> Field.LogicalType.DATE;
            // Ossie 有三种时间类型,内部都归为 TIMESTAMP:
            // 编译时只需要知道「能不能做时间截断」,不需要区分时区语义
            case "datetime", "datetimetz", "time" -> Field.LogicalType.TIMESTAMP;
            default -> Field.LogicalType.UNKNOWN;
        };
    }

    private static <T> List<T> nullSafe(List<T> list) {
        return list == null ? List.of() : list;
    }

    /** 加载失败。与 {@link com.liusongbo.cairn.spec.plan.RejectionReason} 不同:那是「查询被拒」,这是「模型读不进来」。 */
    public static final class OssieLoadException extends RuntimeException {
        public OssieLoadException(String message) {
            super(message);
        }

        public OssieLoadException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
