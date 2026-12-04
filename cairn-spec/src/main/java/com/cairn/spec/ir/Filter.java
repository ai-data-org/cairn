package com.cairn.spec.ir;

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
    }

    public enum Operator {
        EQ("="), NE("<>"), GT(">"), GTE(">="), LT("<"), LTE("<="),
        IN("IN"), NOT_IN("NOT IN"),
        IS_NULL("IS NULL");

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
