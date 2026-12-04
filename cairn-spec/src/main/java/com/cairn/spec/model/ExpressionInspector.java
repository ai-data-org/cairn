package com.cairn.spec.model;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 表达式里「哪些引用正在被聚合」的文本检测。
 *
 * <h2>为什么是文本检测而不是语法分析</h2>
 *
 * <p>要准确回答「{@code SUM(a.x) / COUNT(b.y)} 里 a 和 b 都是聚合来源吗」,
 * 需要完整实现 Ossie 表达式语言的语法树。那是几千行的工作,
 * 而它换来的只是一个<b>启发式</b>问题的更精确答案 —— 因为 Ossie 表达式
 * 允许任意方言变体,完整的语法分析在这里也不完备。
 *
 * <p>所以选了正则 + 括号配对。它的误判方向是可控的:
 * 多认一个事实表只会让分治聚合更保守(多走一次 CTE),不会产出错数字。
 *
 * <h2>真实的角色应当由模型声明</h2>
 *
 * <p>这个类解决的是「模型没声明时怎么办」。等 Ossie 或非可移植扩展支持
 * 显式的 dataset 角色,就应该优先用它、把这里降级成兜底。
 */
public final class ExpressionInspector {

    /**
     * 聚合函数名。覆盖 Ossie {@code expression_language.md} 里
     * 「多行 → 单值」的那一组。
     */
    private static final Pattern AGGREGATE_CALL = Pattern.compile(
            "\\b(SUM|COUNT|AVG|MIN|MAX|MEDIAN|STDDEV|STDDEV_POP|STDDEV_SAMP|"
                    + "VARIANCE|VAR_POP|VAR_SAMP|PERCENTILE_CONT|PERCENTILE_DISC|"
                    + "APPROX_COUNT_DISTINCT|APPROX_PERCENTILE|AGG)\\s*\\(",
            Pattern.CASE_INSENSITIVE);

    private ExpressionInspector() {
    }

    /**
     * {@code reference} 是否出现在某个聚合函数的实参里。
     *
     * <p>{@code reference} 通常传 {@code "dataset."}(带点的限定前缀),
     * 这样不会把 {@code store} 误匹配到 {@code store_sales}。
     *
     * @param sql       Ossie SQL 表达式
     * @param reference 要查找的引用前缀,区分大小写
     */
    public static boolean appearsInsideAggregate(String sql, String reference) {
        if (sql == null || sql.isBlank() || reference == null || reference.isEmpty()) {
            return false;
        }
        var m = AGGREGATE_CALL.matcher(sql);
        while (m.find()) {
            int open = sql.indexOf('(', m.start());
            if (open < 0) {
                continue;
            }
            int close = matchingParen(sql, open);
            if (close < 0) {
                continue;
            }
            if (sql.substring(open + 1, close).contains(reference)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 表达式里出现的、属于 {@code datasetName} 的字段引用。
     *
     * <p>用来回答「这个指标读了哪些数据集」—— 分治聚合需要它。
     *
     * <p>只认 {@code dataset.field} 这种带点写法。不带点的字段引用在 Ossie 里
     * 是 dataset-scoped 的(隐含自己的 owner),由调用方结合 owner 处理。
     */
    public static java.util.Set<String> referencedDatasets(String sql, java.util.Set<String> knownDatasets) {
        java.util.Set<String> found = new java.util.LinkedHashSet<>();
        if (sql == null || sql.isBlank()) {
            return found;
        }
        for (String ds : knownDatasets) {
            // 带点前缀,避免 store 匹配到 store_sales
            if (sql.contains(ds + ".")) {
                found.add(ds);
            }
        }
        return found;
    }

    /**
     * 判断一个指标表达式是不是「不可加的」。
     *
     * <p>不可加指<b>不能先按细分粒度聚合再求和</b>:
     * 例如 {@code COUNT(DISTINCT x)} 按天算出 10 与 8,
     * 加起来不等于这两天的去重总数。{@code MEDIAN} 同理。
     *
     * <p>这是保守判定:只要表达式里出现不可加函数,就判为不可加,
     * 哪怕它外面包着 SUM。
     */
    public static boolean isNonAdditive(String sql) {
        if (sql == null || sql.isBlank()) {
            return false;
        }
        String upper = sql.toUpperCase(Locale.ROOT);

        // COUNT(DISTINCT ...) 是不可加的典型
        if (upper.matches("(?s).*\\bCOUNT\\s*\\(\\s*DISTINCT\\b.*")) {
            return true;
        }
        // 这些函数本身不可加
        for (String fn : new String[]{"MEDIAN", "PERCENTILE_CONT", "PERCENTILE_DISC",
                "STDDEV", "STDDEV_POP", "STDDEV_SAMP",
                "VARIANCE", "VAR_POP", "VAR_SAMP",
                "APPROX_COUNT_DISTINCT", "APPROX_PERCENTILE"}) {
            if (upper.contains(fn + "(") || upper.contains(fn + " (")) {
                return true;
            }
        }
        return false;
    }

    /** 从 {@code open} 处的 '(' 找到配对的 ')' 位置。找不到返回 -1。 */
    private static int matchingParen(String s, int open) {
        int depth = 0;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }
}
