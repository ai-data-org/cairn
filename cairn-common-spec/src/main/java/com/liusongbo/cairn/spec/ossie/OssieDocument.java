package com.liusongbo.cairn.spec.ossie;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * Ossie 语义模型文档的原始映射,对应 {@code core-spec/spec.md} 的顶层 schema。
 *
 * <h2>为什么是另一套类型,而不是直接映射到 {@link com.liusongbo.cairn.spec.model.SemanticModel}</h2>
 *
 * <p>Ossie 文档是<b>交换格式</b>:它要为 BI、目录、血缘、AI 各种消费者服务,
 * 所以字段多、默认值宽(见 ADR-0003)。而内部模型要为<b>编译查询</b>服务:
 * 字段少、缺信息就拒绝。
 *
 * <p>把两者分开,好处是:
 * <ul>
 *   <li>Ossie 演进(它还是 0.3.0.dev0)时,只改 {@code ossie} 包</li>
 *   <li>内部模型不必背上 {@code ai_context} / {@code nonportable_extensions} 这些与编译无关的包袱</li>
 *   <li>「Ossie 默认成 ManyToOne,我们默认成 UNKNOWN」这类分歧有明确的发生地</li>
 * </ul>
 *
 * <p>映射在 {@link OssieLoader} 里,是唯一需要同时理解两套类型的地方。
 */
@JsonIgnoreProperties(ignoreUnknown = false)
public record OssieDocument(
        String version,
        String name,
        String description,
        @JsonProperty("ai_context") Object aiContext,
        List<OssieDataset> datasets,
        List<OssieRelationship> relationships,
        List<OssieMetric> metrics,
        @JsonProperty("nonportable_extensions") List<Object> nonportableExtensions
) {

    /**
     * 当前实现针对的规范版本。
     *
     * <p>不强制相等:0.3.0.dev0 期间补丁版本会变。但**主次版本**要对得上,
     * 否则字段语义可能已经改了 —— 那种情况下静默按旧语义解释是危险的。
     */
    public static final String SUPPORTED_VERSION_PREFIX = "0.3.";

    /** 版本是否落在本实现支持的范围内。 */
    public boolean versionSupported() {
        return version != null && version.startsWith(SUPPORTED_VERSION_PREFIX);
    }

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record OssieDataset(
            String name,
            String source,
            @JsonProperty("primary_key") List<String> primaryKey,
            @JsonProperty("unique_keys") List<List<String>> uniqueKeys,
            String description,
            @JsonProperty("ai_context") Object aiContext,
            List<OssieField> fields,
            /** dataset-scoped 指标。见 Ossie 「Metric Scoping」。 */
            List<OssieMetric> metrics,
            @JsonProperty("nonportable_extensions") List<Object> nonportableExtensions
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record OssieField(
            String name,
            OssieExpression expression,
            OssieDimension dimension,
            String label,
            @JsonProperty("display_name") String displayName,
            String description,
            String datatype,
            @JsonProperty("ai_context") Object aiContext,
            @JsonProperty("extended_metadata") Object extendedMetadata,
            @JsonProperty("nonportable_extensions") List<Object> nonportableExtensions
    ) {}

    /** 字段的维度元数据。只有 {@code is_time} 影响编译(时间粒度下推)。 */
    @JsonIgnoreProperties(ignoreUnknown = false)
    public record OssieDimension(
            @JsonProperty("is_time") Boolean isTime
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record OssieMetric(
            String name,
            OssieExpression expression,
            @JsonProperty("display_name") String displayName,
            String description,
            String datatype,
            @JsonProperty("ai_context") Object aiContext,
            @JsonProperty("nonportable_extensions") List<Object> nonportableExtensions
    ) {}

    /**
     * 表达式:可移植写法 {@code sql} + 各方言变体 {@code dialects}。
     *
     * <p>Cairn 只读 {@code sql}(Ossie SQL 2026)。方言变体在 M1 渲染阶段再考虑 ——
     * 那时才知道目标方言,现在解析出来只是浪费。
     */
    @JsonIgnoreProperties(ignoreUnknown = false)
    public record OssieExpression(
            String sql,
            List<OssieDialectExpression> dialects
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = false)
    public record OssieDialectExpression(
            String dialect,
            String expression
    ) {}

    /**
     * 关系。
     *
     * <p>{@code nonportable_extensions} 里承载 Cairn 的层级声明
     * （{@code vendor_name: cairn, data.hierarchy: Dept}）—— 见 ADR-0029。
     *
     * <p><b>{@code cardinality} 保持为 String 而不是枚举</b>:Ossie 允许未来加取值,
     * 用 String 承接后由映射层判断「认不认识」。用枚举 + {@code FAIL_ON_UNKNOWN}
     * 会让一个新取值直接导致整个文档加载失败,而正确的反应是
     * 「这条边我们看不懂基数 → 记为 UNKNOWN → 依赖它的查询被拒」。
     */
    @JsonIgnoreProperties(ignoreUnknown = false)
    public record OssieRelationship(
            String name,
            String from,
            String to,
            @JsonProperty("from_columns") List<String> fromColumns,
            @JsonProperty("to_columns") List<String> toColumns,
            String cardinality,
            @JsonProperty("ai_context") Object aiContext,
            @JsonProperty("nonportable_extensions") List<Object> nonportableExtensions
    ) {}
}
