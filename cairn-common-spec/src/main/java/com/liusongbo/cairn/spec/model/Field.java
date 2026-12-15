package com.liusongbo.cairn.spec.model;

/**
 * 一个字段：可以分组、筛选，或出现在指标表达式里。
 *
 * <p>对应 Ossie 的 {@code datasets[].fields[]} 一项。
 *
 * <p>{@code expression} 是 Ossie SQL 表达式语言的子集（见 Ossie 的
 * {@code expression_language.md}）。Cairn 不解析它 —— 它被原样传给方言渲染器。
 * 理由是：表达式是**模型作者写的**，不是用户输入的，所以没有注入面；
 * 而完整解析一套 SQL 表达式子集是巨大的工作量，收益不成比例。
 *
 * <p>但要注意：{@code expression} 里的字段引用在 Ossie 里是<b>物理列名</b>
 * （指向 dataset 的 source），不是别的 field 名。这一条容易被误解，所以写在类型上。
 *
 * @param name       字段名，dataset 内唯一
 * @param expression Ossie SQL 表达式，通常就是列名
 * @param isTime     是否时间字段 —— 时间粒度的下推只对时间字段生效
 * @param datatype   逻辑类型，用于判断能否做时间下推与数值聚合
 * @param description 业务含义，会进入给 agent 的元数据
 * @param concept     这个字段在业务上属于哪个概念（本体里的概念名）。
 *                    <b>为空表示没有概念归属</b> —— 那是常见情况，
 *                    不是错误。见 ADR-0013：概念用来做子类型闭包展开。
 *
 *                    <p>来源是 Ossie 的 {@code nonportable_extensions}：
 *                    用厂商扩展承载 Cairn 特有的信息，不改 core spec ——
 *                    改了会让别的工具读不懂这份模型。
 */
public record Field(
        String name,
        String expression,
        boolean isTime,
        LogicalType datatype,
        String description,
        String concept
) {

    public Field {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("字段名不能为空");
        }
        concept = (concept == null || concept.isBlank()) ? null : concept.trim();
        if (expression == null || expression.isBlank()) {
            throw new IllegalArgumentException("字段「" + name + "」缺少表达式");
        }
        datatype = datatype == null ? LogicalType.UNKNOWN : datatype;
        description = (description == null || description.isBlank()) ? null : description.trim();
    }

    /** 兼容构造器：没有概念归属。 */
    public Field(String name, String expression, boolean isTime,
                 LogicalType datatype, String description) {
        this(name, expression, isTime, datatype, description, null);
    }

    /** 这个字段有没有概念归属。 */
    public boolean hasConcept() {
        return concept != null;
    }

    /** 便捷构造：大多数字段是普通列。 */
    public static Field column(String name, LogicalType type) {
        return new Field(name, name, type == LogicalType.DATE || type == LogicalType.TIMESTAMP,
                type, null, null);
    }

    public static Field time(String name, LogicalType type) {
        return new Field(name, name, true, type, null, null);
    }

    /**
     * Ossie 的逻辑类型。只保留编译需要的区分：
     * 数值能否聚合、时间能否截断、其他原样传递。
     */
    public enum LogicalType {
        INTEGER, DECIMAL, FLOAT,
        DATE, TIMESTAMP,
        STRING, BOOLEAN,
        /** 未声明：不参与时间截断，不参与数值聚合推断。 */
        UNKNOWN;

        public boolean isNumeric() {
            return this == INTEGER || this == DECIMAL || this == FLOAT;
        }

        public boolean isTemporal() {
            return this == DATE || this == TIMESTAMP;
        }
    }
}
