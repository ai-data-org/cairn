package com.liusongbo.cairn.spec.ir;

import java.util.Locale;

/**
 * 结果排序：按某个指标或分组维度升序/降序。
 *
 * <p>排序字段**必须**是本次查询的指标名或 groupBy 里的维度引用（原样匹配）。
 * 这一点由规划器校验 —— 排序一个没被选出来的列，在不同库里表现不一：
 * 有的允许、有的报错、有的在接受表达式时按另一套规则解释。只允许按已选出的
 * 结果列排序，语义明确且各库一致。
 *
 * <p>方向缺省为 {@link Direction#ASC}。未知方向直接报错，不回落。
 */
public record OrderBy(String field, Direction direction) {

    public OrderBy {
        if (field == null || field.isBlank()) {
            throw new IllegalArgumentException("排序条件缺字段名");
        }
        field = field.trim();
        direction = direction == null ? Direction.ASC : direction;
    }

    public enum Direction {
        ASC, DESC
    }

    public static OrderBy asc(String field) {
        return new OrderBy(field, Direction.ASC);
    }

    public static OrderBy desc(String field) {
        return new OrderBy(field, Direction.DESC);
    }

    /**
     * 解析方向。空值默认升序；不认识的取值抛异常（不回落）。
     */
    public static Direction parseDirection(String raw) {
        if (raw == null || raw.isBlank()) {
            return Direction.ASC;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "asc", "ascending", "升序" -> Direction.ASC;
            case "desc", "descending", "降序" -> Direction.DESC;
            default -> throw new IllegalArgumentException(
                    "不认识的排序方向：" + raw + "（可用 asc / desc）");
        };
    }
}
