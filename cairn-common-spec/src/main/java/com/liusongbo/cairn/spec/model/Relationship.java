package com.liusongbo.cairn.spec.model;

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
 * @param hierarchy   这条边实现的是哪个概念上的父子层级（如 {@code Dept}）。
 *                    <b>为空表示它是普通关系</b> —— 那是绝大多数情况。
 *
 *                    <p>非空时它是一条**父子边**：{@code from} 是子节点、
 *                    持有点向父亲的列；{@code to} 是父节点、持有节点自己的标识列。
 *                    约束见 {@link com.liusongbo.cairn.spec.model.SemanticModel} 的构造校验。
 *
 *                    <p>为什么标在关系上而不是概念上：概念在本体里，本体不知道
 *                    表；而层级查询最终要落到「哪一列指向哪一列」。声明在这里，
 *                    编译期就不必猜「这两个名字看起来像一对」。
 * @param closure     预先展开好的闭包表（ADR-0030）。为空表示这张层级表没有，
 *                    层级筛选只能编译成递归 CTE —— 于是方言不支持递归时只能拒绝。
 *
 *                    <p>非空时层级筛选**走闭包表**，即使是支持递归的方言：
 *                    作者声明它通常是为了性能，而且它给了 MySQL / PG 上
 *                    一条能与递归结果对照的路径。
 */
public record Relationship(
        String name,
        String from,
        String to,
        java.util.List<String> fromFields,
        java.util.List<String> toFields,
        Cardinality cardinality,
        String hierarchy,
        ClosureTable closure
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
        hierarchy = (hierarchy == null || hierarchy.isBlank()) ? null : hierarchy.trim();
    }

    /** 兼容构造器：普通关系，不承载层级。 */
    public Relationship(String name, String from, String to,
                        java.util.List<String> fromFields, java.util.List<String> toFields,
                        Cardinality cardinality) {
        this(name, from, to, fromFields, toFields, cardinality, null, null);
    }

    /** 层级关系，但没有闭包表 —— 层级筛选走递归。 */
    public Relationship(String name, String from, String to,
                        java.util.List<String> fromFields, java.util.List<String> toFields,
                        Cardinality cardinality, String hierarchy) {
        this(name, from, to, fromFields, toFields, cardinality, hierarchy, null);
    }

    /** 这条边是不是某个概念的父子层级。 */
    public boolean isHierarchy() {
        return hierarchy != null;
    }

    /** 这条层级边有没有预先展开的闭包表。 */
    public boolean hasClosure() {
        return isHierarchy() && closure != null;
    }

    /** 反向关系：方向与基数都翻转。用于从「一」侧往「多」侧遍历。 */
    public Relationship reversed() {
        // 反向边**保留** hierarchy：层级说的不是「行数怎么变」，而是
        // 「这两列是一对父子」。方向由 (fromFields, toFields) 决定 ——
        // 反向之后它们对调了，父子关系也跟着对调，那是对的。
        //
        // 丢掉它在反向遍历层级时会变成「这条边不是层级边」，于是
        // 「往上找祖先」在规划期找不到绑定，用户看到的是「模型没配层级」——
        // 而他明明配了。
        return new Relationship(name + ":reversed", to, from, toFields, fromFields,
                cardinality.reversed(), hierarchy, closure);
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
