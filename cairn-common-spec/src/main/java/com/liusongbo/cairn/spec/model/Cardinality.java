package com.liusongbo.cairn.spec.model;

/**
 * 一条关系边会把行数放大到多少。
 *
 * <h2>为什么这个枚举是整个项目的根</h2>
 *
 * <p>fan trap 的成因只有一个：**join 之后行数变了，而聚合不知道**。
 * 一个能返回正确数字的语义层，必须在规划阶段就回答「走这条边，行数会变多还是变少」。
 * 没有这个信息，规划器只能猜，而猜错的表现是一个**合法、合理、错误**的数字。
 *
 * <p>所以基数不是「可选元数据」，是编译正确性的必要输入。缺失即拒绝编译，
 * 而不是回落成某个默认值 —— 见 {@link Cardinality#UNKNOWN}。
 *
 * <h2>方向的约定</h2>
 *
 * <p>Ossie 的 relationship 用 {@code from} / {@code to} 表示方向，其中
 * {@code from} 是「多」的一侧、{@code to} 是「一」的一侧。本枚举不重复方向，
 * 只描述「从 from 走到 to 时行数如何变化」，避免两处方向定义互相矛盾。
 *
 * <p>因此 {@link #MANY_TO_ONE} 的语义是：从 from 遍历到 to，行数**不增**（通常减少）。
 * 反向遍历则等价于 {@link #ONE_TO_MANY}。
 */
public enum Cardinality {

    /**
     * 多对一：{@code from} 的每一行最多对应 {@code to} 的一行。
     *
     * <p>这是 join 的正确形态 —— 事实表指向维度表。沿这个方向聚合是安全的：
     * 一行的 measure 不会被复制。
     */
    MANY_TO_ONE,

    /**
     * 一对多：{@code from} 的一行会展开成 {@code to} 的多行。
     *
     * <p><strong>这是 fan trap 的来源。</strong>如果聚合发生在这次 join 之后，
     * 来自 {@code from} 一侧的 measure 会被重复累加。
     *
     * <p>注意：这个方向本身不必然错误。当 {@code to} 是被聚合的一侧
     * （即我们要 COUNT/SUM 的是子表的行），一对多是正确的。
     * 错误只发生在「聚合的字段属于被展开的那一侧」时。
     */
    ONE_TO_MANY,

    /** 一对一：两侧行数不变。 */
    ONE_TO_ONE,

    /**
     * 未声明。
     *
     * <p><strong>不是「未知所以放过」，而是「未知所以拒绝」。</strong>
     * 一个没有基数信息的关系边无法参与正确性证明，编译器必须把它当成不可用：
     * 任何依赖它的路径都会被判为 {@link com.liusongbo.cairn.spec.plan.RejectionReason#UNSAFE_FANOUT}，
     * 并提示模型作者补上基数。
     *
     * <p>这个取值的措辞是「未声明」而不是「未知」，因为它描述的是**模型的状态**，
     * 不是引擎的能力。引擎有能力处理任何一条被声明过的边。
     */
    UNKNOWN;

    /** 沿这条边走，行数是否可能变多。用于判断聚合位置是否安全。 */
    public boolean mayExpandRows() {
        return this == ONE_TO_MANY || this == UNKNOWN;
    }

    /** 反向遍历时的基数。 */
    public Cardinality reversed() {
        return switch (this) {
            case MANY_TO_ONE -> ONE_TO_MANY;
            case ONE_TO_MANY -> MANY_TO_ONE;
            case ONE_TO_ONE -> ONE_TO_ONE;
            // 未声明没有反向概念：反向仍然是「不知道」，不是「知道」
            case UNKNOWN -> UNKNOWN;
        };
    }
}
