package com.liusongbo.cairn.spec.model;

/**
 * 一个指标：把哪些 measure 加起来，得到什么数。
 *
 * <p>对应 Ossie 的 {@code datasets[].metrics[]}（dataset-scoped）与 {@code metrics[]}
 * （model-scoped）。Cairn 内部统一成一种形态，用一个 {@code owner} 区分：
 *
 * <ul>
 *   <li>{@code owner != null} —— dataset-scoped，表达式在这个 dataset 内求值</li>
 *   <li>{@code owner == null} —— model-scoped，表达式可以跨 dataset</li>
 * </ul>
 *
 * <h2>为什么 {@code additive} 是必填而不是推断的</h2>
 *
 * <p>分治聚合（aggregate locality）的前提是：一个 measure 能在自己的粒度上先聚合，
 * 再与其它 measure 的结果合并。<b>这要求 measure 是可加的</b> ——
 * {@code SUM(a) + SUM(b)} 等于 {@code SUM(a+b)}，但 {@code COUNT(DISTINCT x)}
 * 和 {@code MEDIAN} 不满足。
 *
 * <p>如果靠解析表达式来推断是否可加，就得完整实现 Ossie 表达式的语义分析。
 * 让模型作者显式声明，代价是一个布尔字段，收益是判定可靠。
 * <b>声明错的后果由模型作者承担</b>，引擎只管执行声明的语义 —— 这在
 * {@link com.liusongbo.cairn.spec.plan.RejectionReason#NON_ADDITIVE_MEASURE} 的提示里会说明。
 *
 * @param name        指标名，模型内唯一
 * @param owner       dataset-scoped 时所属 dataset 名；model-scoped 时为 null
 * @param expression  Ossie SQL 聚合表达式
 * @param datatype    结果类型
 * @param additive    能否跨粒度先聚合再合并
 * @param description 业务含义
 */
public record Metric(
        String name,
        String owner,
        String expression,
        Field.LogicalType datatype,
        boolean additive,
        String description
) {

    public Metric {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("指标名不能为空");
        }
        if (expression == null || expression.isBlank()) {
            throw new IllegalArgumentException("指标「" + name + "」缺少表达式");
        }
        datatype = datatype == null ? Field.LogicalType.UNKNOWN : datatype;
        description = (description == null || description.isBlank()) ? null : description.trim();
    }

    public boolean isDatasetScoped() {
        return owner != null && !owner.isBlank();
    }
}
