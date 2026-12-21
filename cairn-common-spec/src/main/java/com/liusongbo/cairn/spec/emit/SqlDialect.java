package com.liusongbo.cairn.spec.emit;

/**
 * 方言：把与 SQL 语法相关的差异集中到一处。
 *
 * <h2>为什么先做 MySQL / PG / Doris</h2>
 *
 * <p>这三个覆盖了大多数「开源栈 + 国产 MPP」的组合，而且它们的差异是**可控的**：
 * 标识符引号、时间截断函数、LIMIT 写法。差异大的（Oracle 的 {@code CONNECT BY}、
 * Hive 的 {@code LATERAL VIEW}）留到需要时再加，而不是现在就猜。
 *
 * <h2>时间截断是这里最危险的一项</h2>
 *
 * <p>{@code DATE_TRUNC('month', d)} 在 PG 与 Doris 一致，但 MySQL 8 没有这个函数，
 * 要用 {@code DATE_FORMAT(d, '%Y-%m-01')}。写错的表现是**分组粒度悄悄变细或变粗**：
 * 数字都在，只是分成了不对的组。所以每种方言的截断都有独立测试。
 */
public interface SqlDialect {

    /** 方言标识，用于报错与审计。 */
    String name();

    /**
     * 把标识符包起来。
     *
     * <p>MySQL 用反引号，PG / Doris 用双引号。混用会得到语法错误 ——
     * 这还算好的；更糟的是某些库在宽松模式下接受它并当成字面量。
     */
    String quote(String identifier);

    /**
     * 时间截断表达式。
     *
     * @param expression 时间列表达式（已加引号或已是函数调用）
     * @param unit       {@code "month"} 或 {@code "year"}
     */
    String dateTrunc(String unit, String expression);

    /** 参数占位符。返回 {@code ?} 表示用 JDBC 预编译参数绑定。 */
    default String placeholder() {
        return "?";
    }

    /**
     * 这个方言支持递归 CTE 吗。
     *
     * <h2>为什么这是一个能力位，而不是「试试看」</h2>
     *
     * <p>Doris 2.1 实测：{@code WITH RECURSIVE} 是语法错误，
     * 而写 {@code WITH h AS (... h ...)} 的自引用会报 {@code Unknown table 'h'}。
     * 也就是说它既没有递归语法，也不会把自引用当成递归。
     *
     * <p>没有能力位的做法是「先生成再看库报错」—— 用户会看到
     * {@code errCode = 2, detailMessage = Syntax error}，那既不是他的错，
     * 也没告诉他「这个库根本做不到」。所以这里显式声明，
     * 由编译器翻译成一条拒绝，说明原因与可选做法。
     */
    default boolean supportsRecursiveCte() {
        return true;
    }

    /** LIMIT 子句。参数已渲染成整数字面量（不是用户输入，无注入面）。 */
    default String limitClause(int n) {
        return "LIMIT " + n;
    }

    // ── 内置方言 ──

    /** MySQL 8+。反引号，无 DATE_TRUNC。 */
    SqlDialect MYSQL = new SqlDialect() {
        @Override
        public String name() {
            return "mysql";
        }

        @Override
        public String quote(String identifier) {
            return "`" + identifier.replace("`", "``") + "`";
        }

        @Override
        public String dateTrunc(String unit, String expression) {
            // MySQL 8 没有 DATE_TRUNC。用 DATE_FORMAT 构造月初/年初，再转成 DATE。
            // 不用 STR_TO_DATE（它对格式串更挑剔，且在某些 sql_mode 下行为不同）。
            return switch (unit) {
                case "month" -> "DATE_FORMAT(" + expression + ", '%Y-%m-01')";
                case "year" -> "DATE_FORMAT(" + expression + ", '%Y-01-01')";
                default -> throw new IllegalArgumentException(
                        "MySQL 方言不支持按「" + unit + "」截断");
            };
        }
    };

    /** PostgreSQL。双引号，有 DATE_TRUNC。 */
    SqlDialect POSTGRESQL = new SqlDialect() {
        @Override
        public String name() {
            return "postgresql";
        }

        @Override
        public String quote(String identifier) {
            return "\"" + identifier.replace("\"", "\"\"") + "\"";
        }

        @Override
        public String dateTrunc(String unit, String expression) {
            return "DATE_TRUNC('" + unit + "', " + expression + ")";
        }
    };

    /** Apache Doris。语法接近 MySQL（反引号），有 DATE_TRUNC，但**没有递归 CTE**。 */
    SqlDialect DORIS = new SqlDialect() {
        @Override
        public String name() {
            return "doris";
        }

        @Override
        public String quote(String identifier) {
            return "`" + identifier.replace("`", "``") + "`";
        }

        @Override
        public String dateTrunc(String unit, String expression) {
            return "DATE_TRUNC(" + expression + ", '" + unit + "')";
        }

        /**
         * 2.1.7 实测不支持。
         *
         * <p>{@code WITH RECURSIVE h(id) AS (...)} → {@code Syntax error ... Encountered: IDENTIFIER}；
         * 去掉 {@code RECURSIVE} 写成 {@code WITH h AS (... JOIN h ...)} →
         * {@code Unknown table 'h'}。两种写法都不成立。
         */
        @Override
        public boolean supportsRecursiveCte() {
            return false;
        }
    };

    /** 按名字取方言。不认识的方言抛异常，**不回落默认方言**。 */
    static SqlDialect of(String name) {
        return switch (name.toLowerCase(java.util.Locale.ROOT)) {
            case "mysql" -> MYSQL;
            case "postgresql", "pg", "postgres" -> POSTGRESQL;
            case "doris" -> DORIS;
            default -> throw new IllegalArgumentException(
                    "不支持的方言：" + name + "（支持 mysql / postgresql / doris）");
        };
    }
}
