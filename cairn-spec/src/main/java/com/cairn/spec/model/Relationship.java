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
        // 自关联（from == to）是合法的，见 ADR-0006。
        //
        // 关键约束：自关联要求 SQL 里同一张表出现两次，必须用两个别名区分。
        // 所以关系名不能与「普通关系」的解析方式混淆 —— 渲染器按
        // (dataset, 角色) 分配别名，角色由关系名派生。见 SqlRenderer 的 AliasMap。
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

    /**
     * 是否自关联（两端是同一个 dataset）。
     *
     * <p>自关联要求渲染器为同一张表分配**两个**别名，
     * 见 ADR-0006 与 SqlRenderer 的角色化别名。
     */
    public boolean isSelfJoin() {
        return from.equals(to);
    }
}
