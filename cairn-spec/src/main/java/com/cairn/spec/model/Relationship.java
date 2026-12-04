package com.cairn.spec.model;

/**
 * 一条关系：两个 dataset 通过哪些字段相连，以及这条边会不会放大行数。
 *
 * <p>对应 Ossie 的 {@code relationships[]} 一项。与 Ossie 的差异只有一处：
 * Ossie 用 {@code from} / {@code to} 的方向隐含基数，这里把它显式化成
 * {@link Cardinality}。方向信息保留，因为它是判断「谁指向谁」的唯一依据。
 *
 * @param name       关系名，模型内唯一
 * @param from       多的一侧（外键所在）
 * @param to         一的一侧（主键所在）
 * @param fromFields from 一侧的连接字段
 * @param toFields   to 一侧的连接字段，长度必须与 fromFields 一致
 * @param cardinality 走 from → to 时行数如何变化
 */
public record Relationship(
        String name,
        String from,
        String to,
        java.util.List<String> fromFields,
        java.util.List<String> toFields,
        Cardinality cardinality
) {

    public Relationship {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("关系名不能为空");
        }
        if (from == null || from.isBlank() || to == null || to.isBlank()) {
            throw new IllegalArgumentException("关系「" + name + "」缺少 from 或 to");
        }
        if (from.equals(to)) {
            // 自关联在 Ossie 里是合法的（例如 Dept.parent），但第一版不支持：
            // 它需要按角色别名区分两侧，而这会牵动整个别名分配逻辑。
            // 明确拒绝，而不是让它在渲染阶段生成一张表 join 自己却没有别名。
            throw new IllegalArgumentException(
                    "关系「" + name + "」是自关联，第一版不支持");
        }
        fromFields = fromFields == null ? java.util.List.of() : java.util.List.copyOf(fromFields);
        toFields = toFields == null ? java.util.List.of() : java.util.List.copyOf(toFields);
        if (fromFields.isEmpty() || toFields.isEmpty()) {
            throw new IllegalArgumentException("关系「" + name + "」的连接字段不能为空");
        }
        // Ossie 规范要求两侧字段数一致。不一致的复合键会在渲染时生成语法错误，
        // 或者更糟：生成一个语法正确但语义错位的 on 条件。
        if (fromFields.size() != toFields.size()) {
            throw new IllegalArgumentException(
                    "关系「" + name + "」两侧字段数不一致：" + fromFields.size() + " vs " + toFields.size());
        }
        cardinality = cardinality == null ? Cardinality.UNKNOWN : cardinality;
    }

    /** 反向关系：方向与基数都翻转。用于从「一」侧往「多」侧遍历。 */
    public Relationship reversed() {
        return new Relationship(name + ":reversed", to, from, toFields, fromFields, cardinality.reversed());
    }
}
