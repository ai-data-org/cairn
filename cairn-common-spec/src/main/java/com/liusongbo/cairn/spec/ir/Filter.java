package com.liusongbo.cairn.spec.ir;

/**
 * 一个筛选条件：某个字段与某个值的关系。
 *
 * <h2>为什么值不是「裸字符串」</h2>
 *
 * <p>值最终会进 SQL。若这里是 {@code String}，渲染器就得自己决定加不加引号，
 * 而那个决定一旦做错就是注入面。这里用 {@link Value} 分开表示
 * 「数字」与「文本」，渲染器按类型处理，不做猜测。
 *
 * <p>注意：真正的注入防线是<b>参数化</b>（M1 的渲染器用占位符 + 绑定参数）。
 * 这个类型化只是让占位符与值一一对应时不会接错位置。
 */
public record Filter(
        String field,
        Operator operator,
        Value value
) {

    public Filter {
        if (field == null || field.isBlank()) {
            throw new IllegalArgumentException("筛选条件缺字段名");
        }
        if (operator == null) {
            throw new IllegalArgumentException("筛选条件缺比较符");
        }
        if (value == null) {
            throw new IllegalArgumentException("筛选条件缺值：" + field);
        }
        if (operator == Operator.IS_NULL && !(value instanceof Value.Null)) {
            // IS NULL 不接受右边的值。写错时会渲染出 `x IS NULL 'abc'` —— 语法错，
            // 但更糟的是有人可能「顺手」改成忽略值，于是条件静默失效。
            throw new IllegalArgumentException("IS NULL 不接受值：" + field);
        }
        if (operator != Operator.IS_NULL && value instanceof Value.Null) {
            throw new IllegalArgumentException(
                    "只有 IS NULL 可以接受空值；要判断空请用 IS NULL：" + field);
        }
        // 层级操作符与层级值必须成对出现。写错方向时最坏的情况是
        // 渲染器把 Hierarchy 当成普通值绑进 `IN (?)` —— 那会生成
        // 一个语法错，或者更糟：一个 SQL 能跑、但只匹配了种子值的查询。
        boolean hierarchyOp = operator == Operator.IN_SUBTREE
                || operator == Operator.IN_ANCESTORS;
        if (hierarchyOp != (value instanceof Value.Hierarchy)) {
            throw new IllegalArgumentException(hierarchyOp
                    ? field + "：" + operator + " 需要层级值（概念名 + 起点）"
                    : field + "：层级值只能配 IN_SUBTREE / IN_ANCESTORS 使用");
        }
        // 前缀匹配只对文本有意义：数字/布尔的 LIKE 在库之间语义不一致。
        // 多值（主体属性里的多组织路径）用列表表达，渲染成多个 OR。
        if (operator == Operator.STARTS_WITH) {
            if (value instanceof Value.Text) {
                // ok
            } else if (value instanceof Value.List list) {
                for (Value item : list.items()) {
                    if (!(item instanceof Value.Text)) {
                        throw new IllegalArgumentException(
                                "STARTS_WITH 的值必须是文本：" + field);
                    }
                }
            } else {
                throw new IllegalArgumentException(
                        "STARTS_WITH 的值必须是文本或文本列表：" + field);
            }
        }
    }

    public enum Operator {
        EQ("="), NE("<>"), GT(">"), GTE(">="), LT("<"), LTE("<="),
        IN("IN"), NOT_IN("NOT IN"),
        IS_NULL("IS NULL"),
        /**
         * 前缀匹配（{@code col LIKE 'value%'}）。组织物化路径的正确语义：
         * {@code /HQ/华东/} 覆盖其全部下级。值里的 {@code %}、{@code _} 与转义符
         * 由渲染器转义并绑定参数，不拼进 SQL。
         *
         * <p>多值（例如主体属性 {@code $attr.org_code_paths} 里多个组织路径）
         * 用 {@link Value.List} 表示，渲染成带括号的多个 LIKE OR。
         */
        STARTS_WITH("LIKE"),
        /**
         * 「这个值，以及它下面所有的」。见 {@link Value.Hierarchy}。
         *
         * <p>与 {@link #IN} 的区别不是语法，是**语义**：{@code IN ('d2')} 只匹配 d2
         * 自己，{@code IN_SUBTREE('d2')} 匹配 d2 及其整棵子树。两者生成的 SQL
         * 形状差别很大（后者是一段递归 CTE），所以必须是不同的操作符 ——
         * 用同一个操作符靠值来区分，等于把语义藏进字符串。
         */
        IN_SUBTREE("IN"),
        /** 同上，但走的是「向上」：这个值的所有祖先。 */
        IN_ANCESTORS("IN");

        private final String symbol;

        Operator(String symbol) {
            this.symbol = symbol;
        }

        public String symbol() {
            return symbol;
        }

        /** 是否需要右侧值。 */
        public boolean takesValue() {
            return this != IS_NULL;
        }
    }

    /** 筛选值。分开数字与文本，让渲染器不必猜要不要加引号。 */
    public sealed interface Value {

        /**
         * 层级筛选：某个概念的一棵子树 / 一条祖先链。
         *
         * <h2>为什么值里要带概念名，而不是直接带物理列</h2>
         *
         * <p>这一层是<b>用户表达</b>（「技术体系下面所有部门」），不该已经绑定到
         * 某张表上。用户说得出的是「Dept 这棵树上 d2 的子树」，
         * 而 {@code dept_id} / {@code parent_id} 是哪两列，是模型的事。
         *
         * <p>绑定发生在编译期（{@code Cairn.compile}）：概念名要能在模型里
         * 找到**唯一**一条标了层级的自关联关系，否则拒绝。渲染器只做
         * 「按已经验证过的绑定拼 SQL」，不重复判断。
         *
         * @param concept 概念名。模型里用 {@code nonportable_extensions} 声明
         *                「这条自关联实现的是这个概念上的父子关系」
         * @param seed    起点值。子树从它往下，祖先链从它往上
         */
        record Hierarchy(String concept, Value seed) implements Value {
            public Hierarchy {
                if (concept == null || concept.isBlank()) {
                    throw new IllegalArgumentException("层级筛选缺概念名");
                }
                if (seed == null || seed instanceof List || seed instanceof Null) {
                    // 层级筛选的起点必须是**一个**具体值：一棵子树不能有多个根
                    // （那其实就是两次筛选，语义是并集，交给两个条件表达更清楚）
                    throw new IllegalArgumentException(
                            "层级筛选的起点必须是一个具体值：" + concept);
                }
            }
        }

        record Number(double value) implements Value {}

        record Text(String value) implements Value {
            public Text {
                if (value == null) {
                    throw new IllegalArgumentException("文本值不能为 null");
                }
            }
        }

        record Bool(boolean value) implements Value {}

        /** IN 的候选集合。空集合会在规划期被判为「永远不成立」，见规划器的处理。 */
        record List(java.util.List<Value> items) implements Value {
            public List {
                items = items == null ? java.util.List.of() : java.util.List.copyOf(items);
            }
        }

        /** IS NULL 专用的空值标记。 */
        record Null() implements Value {}

        static Value number(double v) {
            return new Number(v);
        }

        static Value text(String v) {
            return new Text(v);
        }

        static Value bool(boolean v) {
            return new Bool(v);
        }
    }
}
