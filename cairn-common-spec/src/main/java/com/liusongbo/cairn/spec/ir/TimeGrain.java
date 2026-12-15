package com.liusongbo.cairn.spec.ir;

/**
 * 时间维度分组粒度。
 *
 * <h2>为什么不支持周与季度</h2>
 *
 * <p>周起始日、ISO 周编号、季度函数名在各大数据库上差异显著:
 * MySQL 用 {@code WEEK()} 且默认周起始是周日,Doris 与 PG 用
 * {@code DATE_TRUNC('week')} 且从周一开始,Oracle 用 {@code TRUNC(d,'IW')}。
 * 这些差异会导致**同一份模型在不同库上算出的周分组不一样**,而结果看起来都正常。
 *
 * <p>在能证明各库语义一致之前,不支持比支持更安全。
 * 不支持的取值不会被悄悄降级成 DAY —— 那会让「按周看」静默变成「按天看」,
 * 比拒绝更糟。
 */
public enum TimeGrain {

    /** 不截断。日期列原样分组。 */
    DAY,
    MONTH,
    YEAR;

    /**
     * 解析。
     *
     * @throws IllegalArgumentException 取值不支持。**不回落成 DAY** —— 见类注释。
     */
    public static TimeGrain parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return DAY;
        }
        return switch (raw.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "day", "日", "天" -> DAY;
            case "month", "月" -> MONTH;
            case "year", "年" -> YEAR;
            case "week", "周", "quarter", "季" ->
                    throw new IllegalArgumentException(
                            "暂不支持按「" + raw + "」分组：各数据库的周/季度语义不一致，"
                                    + "在能证明一致之前不提供，避免同一模型在不同库算出不同结果");
            default -> throw new IllegalArgumentException("不认识的时间粒度：" + raw);
        };
    }

    /** 是否做截断。DAY 不截断。 */
    public boolean truncates() {
        return this != DAY;
    }
}
