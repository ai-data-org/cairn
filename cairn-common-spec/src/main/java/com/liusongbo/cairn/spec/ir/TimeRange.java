package com.liusongbo.cairn.spec.ir;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;

/**
 * 时间范围筛选：对某个时间字段取半开区间 {@code [from, to)}。
 *
 * <h2>为什么是半开区间</h2>
 *
 * <p>闭区间在时间戳上会产生「到某天几点为止」的歧义；日期列用闭区间时，
 * 「到 1 月 31 日」到底是包含 1 月 31 日全天还是到 1 月 31 日零点，不同的人
 * 理解不同。半开区间 {@code from <= t < to} 没有这个问题，相邻区间首尾相接
 * 不重不漏。
 *
 * <h2>时间类型</h2>
 *
 * <p>{@code from} / {@code to} 用 ISO-8601 写：{@code YYYY-MM-DD}（日期）或
 * {@code YYYY-MM-DDTHH:mm[:ss]}（本地时间）。两端都可省略，但至少要有一个。
 * 任何解析失败都直接报错，不猜测、不回落。
 *
 * <p>{@code field} 必须是模型里时间类型/标记为时间维度的字段 —— 由编译器校验。
 */
public record TimeRange(String field, String from, String to) {

    public TimeRange {
        if (field == null || field.isBlank()) {
            throw new IllegalArgumentException("时间范围缺字段名");
        }
        field = field.trim();
        from = normalize(from);
        to = normalize(to);
        if (from == null && to == null) {
            throw new IllegalArgumentException("时间范围至少要给 from 或 to");
        }
        LocalDateTime fromTime = from == null ? null : parseBound(from);
        LocalDateTime toTime = to == null ? null : parseBound(to);
        if (fromTime != null && toTime != null && !fromTime.isBefore(toTime)) {
            throw new IllegalArgumentException(
                    "时间范围的 from 必须早于 to：" + from + " / " + to);
        }
    }

    public boolean hasFrom() {
        return from != null;
    }

    public boolean hasTo() {
        return to != null;
    }

    private static String normalize(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    /**
     * 解析一个边界值。日期按当天零点参与比较。
     *
     * @throws IllegalArgumentException 格式不认识
     */
    public static LocalDateTime parseBound(String raw) {
        String s = raw.trim();
        try {
            if (s.length() == 10) {
                return LocalDate.parse(s).atStartOfDay();
            }
            return LocalDateTime.parse(s);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(
                    "时间范围的取值不是合法的 ISO 日期/时间：" + raw
                            + "（用 YYYY-MM-DD 或 YYYY-MM-DDTHH:mm[:ss]）");
        }
    }

    /** 是否纯日期（决定 JDBC 绑定为 DATE 还是 TIMESTAMP）。 */
    public static boolean isDateOnly(String raw) {
        return raw != null && raw.trim().length() == 10;
    }
}
