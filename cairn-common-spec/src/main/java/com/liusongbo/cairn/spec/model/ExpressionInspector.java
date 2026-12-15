package com.liusongbo.cairn.spec.model;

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
    /**
     * 窗口函数（{@code OVER (...)}）的 {@code PARTITION BY} / {@code ORDER BY}
     * 里引用了哪些**非聚合**列。
     *
     * <h2>为什么需要它</h2>
     *
     * <p>窗口函数作用在聚合之上时（{@code SUM(SUM(x)) OVER (ORDER BY d)}），
     * 它排序依据的那一列**必须出现在 GROUP BY 里** —— 否则 SQL 是错的。
     *
     * <p>实测过一条真实失败：
     *
     * <pre>
     *   -- 不带任何维度时 Cairn 生成的 SQL
     *   SELECT SUM(SUM(amount)) OVER (ORDER BY d ROWS ...) FROM orders
     *   -- MySQL: ERROR 1140 ... nonaggregated column 'orders.d' ...
     *   is incompatible with sql_mode=only_full_group_by
     * </pre>
     *
     * <p>Cairn 把它当成「编译成功」返回了 —— 那违背了「证明不了就不给数字」。
     * 所以需要这个检测，在规划阶段就拦下来。
     *
     * <h2>只认非聚合列</h2>
     *
     * <p>{@code ORDER BY SUM(x)} 是合法的，不需要在 GROUP BY 里。
     * 所以先剥掉聚合调用的实参再匹配，避免把 {@code SUM(x)} 里的 x 误报成
     * 「必须在 GROUP BY」。
     *
     * @param sql          表达式
     * @param knownFields  模型里已知的字段名（不带数据集前缀）。
     *                     只返回这里面的 —— 不认识的名字可能是函数名或别名，
     *                     误报会让一个正确的模型无法发布
     * @return 必须出现在 GROUP BY 里的字段名。空表示没有这个约束
     */
    public static java.util.Set<String> windowOrderByColumns(
            String sql, java.util.Set<String> knownFields) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        if (sql == null || sql.isBlank() || knownFields == null || knownFields.isEmpty()) {
            return out;
        }
        // 找每一个 OVER ( ... )，取括号里的内容
        java.util.regex.Matcher over = OVER_CLAUSE.matcher(sql);
        while (over.find()) {
            int open = sql.indexOf('(', over.start());
            if (open < 0) {
                continue;
            }
            int close = matchingParen(sql, open);
            if (close < 0) {
                continue;
            }
            String body = sql.substring(open + 1, close);
            // 剥掉聚合调用：SUM(a) 里的 a 不需要在 GROUP BY 里
            String stripped = stripAggregateCalls(body);
            // 在剩余文本里找已知字段名
            for (String f : knownFields) {
                if (stripped.matches("(?s).*\\b" + java.util.regex.Pattern.quote(f)
                        + "\\b.*")) {
                    out.add(f);
                }
            }
        }
        return out;
    }

    /**
     * 把**窗口子句里的裸列引用**替换掉（聚合调用内部不动）。
     *
     * <h2>为什么需要它</h2>
     *
     * <p>按月/年汇总时，维度渲染成 {@code DATE_FORMAT(d, '%Y-%m-01')} 并进
     * GROUP BY，而窗口函数仍写着 {@code OVER (ORDER BY d)}。原始列 {@code d}
     * 既没分组也不是聚合值 —— 真库直接拒绝：
     *
     * <pre>
     *   ERROR 1055 ... 't1.d' ... is not in GROUP BY clause ...
     *   incompatible with sql_mode=only_full_group_by
     * </pre>
     *
     * <p>把窗口里的时间列也套上同一个截断就对了（实测通过）：
     * {@code OVER (ORDER BY DATE_FORMAT(t1.d, '%Y-%m-01'))}。
     * 语义上也更对 —— 按月的累计，本来就该按月排序。
     *
     * <p>聚合调用内部**不能**动：{@code OVER (ORDER BY SUM(x))} 是合法的，
     * 而 {@code SUM(DATE_FORMAT(x))} 不是同一个东西。
     *
     * @param sql         表达式
     * @param columns     要替换的裸列名（通常是时间字段的物理列名）
     * @param replacement 每个裸列名 → 替换文本。返回 null/原样表示保留
     * @return 改写后的表达式。没有窗口子句时原样返回
     */
    public static String rewriteWindowColumns(
            String sql, java.util.Set<String> columns,
            java.util.function.UnaryOperator<String> replacement) {
        if (sql == null || sql.isBlank() || columns == null || columns.isEmpty()) {
            return sql;
        }
        java.util.regex.Matcher over = OVER_CLAUSE.matcher(sql);
        StringBuilder out = new StringBuilder();
        int copied = 0;
        while (over.find()) {
            int open = sql.indexOf('(', over.start());
            if (open < 0) {
                continue;
            }
            int close = matchingParen(sql, open);
            if (close < 0) {
                continue;
            }
            out.append(sql, copied, open + 1);
            out.append(rewriteBareColumns(sql.substring(open + 1, close), columns, replacement));
            out.append(')');
            copied = close + 1;
        }
        out.append(sql.substring(copied));
        return out.toString();
    }

    /** 在一段文本里替换裸列名，跳过所有聚合调用的实参。 */
    private static String rewriteBareColumns(
            String body, java.util.Set<String> columns,
            java.util.function.UnaryOperator<String> replacement) {
        // 先标出聚合调用覆盖的区间 —— 那些位置一个字符都不许动
        java.util.List<int[]> protectedSpans = new java.util.ArrayList<>();
        java.util.regex.Matcher agg = AGGREGATE_CALL.matcher(body);
        while (agg.find()) {
            int open = body.indexOf('(', agg.end() - 1);
            int close = open < 0 ? -1 : matchingParen(body, open);
            if (close > 0) {
                protectedSpans.add(new int[]{agg.start(), close + 1});
            }
        }

        StringBuilder out = new StringBuilder();
        int i = 0;
        java.util.regex.Matcher col = COLUMN_BOUNDARY.matcher(body);
        while (i < body.length()) {
            col.region(i, body.length());
            if (!col.find()) {
                out.append(body, i, body.length());
                break;
            }
            String name = col.group();
            if (!columns.contains(name) || inside(protectedSpans, col.start())) {
                // 不是要改的列，或在聚合实参里 —— 原样保留，继续往后找
                out.append(body, i, col.end());
                i = col.end();
                continue;
            }
            String repl = replacement.apply(name);
            out.append(body, i, col.start());
            out.append(repl == null ? name : repl);
            i = col.end();
        }
        return out.toString();
    }

    private static boolean inside(java.util.List<int[]> spans, int pos) {
        for (int[] sp : spans) {
            if (pos >= sp[0] && pos < sp[1]) {
                return true;
            }
        }
        return false;
    }

    /** 代码里的裸标识符。用于按词边界找列名，而不是子串包含。 */
    private static final Pattern COLUMN_BOUNDARY = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /** {@code OVER} 后面跟左括号。允许 {@code OVER w} 这种命名窗口，但这里不解析。 */
    private static final Pattern OVER_CLAUSE = Pattern.compile(
            "\\bOVER\\s*\\(", Pattern.CASE_INSENSITIVE);

    /**
     * 把聚合调用替换成占位符，剩下的就是「裸列引用」。
     *
     * <p>用 {@link #matchingParen} 做配对，所以嵌套的 {@code SUM(CASE WHEN ... END)}
     * 也能正确剥掉。
     */
    private static String stripAggregateCalls(String s) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        java.util.regex.Matcher m = AGGREGATE_CALL.matcher(s);
        while (i < s.length()) {
            m.region(i, s.length());
            if (!m.find()) {
                out.append(s, i, s.length());
                break;
            }
            out.append(s, i, m.start());
            int open = s.indexOf('(', m.end() - 1);
            int close = open < 0 ? -1 : matchingParen(s, open);
            if (close < 0) {
                // 括号配不上：原样保留，宁可保守（不剥）
                out.append(s, m.start(), Math.min(s.length(), m.end()));
                i = m.end();
                continue;
            }
            out.append("0");  // 占位，长度无关
            i = close + 1;
        }
        return out.toString();
    }

    /**
     * 表达式里引用了哪些**字段**。
     *
     * <h2>两种写法都要认</h2>
     *
     * <p>Ossie 表达式里字段引用有两种：
     * <ul>
     *   <li>{@code SUM(orders.amount)} —— 带 dataset 前缀</li>
     *   <li>{@code SUM(amount)} —— 不带，指本 dataset 的字段</li>
     * </ul>
     *
     * <p>血缘要能回答「这个指标读了哪些列」，两种都得认。
     *
     * <h2>按词边界匹配，不做子串包含</h2>
     *
     * <p>{@code sql.contains("amount")} 会把 {@code amount_total} 也算进来。
     * 血缘里多一条边是**假依赖** —— 用户会以为改 amount 会影响
     * 一个其实没用到它的指标，然后去做没必要的排查。
     *
     * <p>所以用 {@code \b} 边界。代价是列名若含正则元字符需要 quote，
     * 这里用 {@link java.util.regex.Pattern#quote} 处理。
     *
     * @param sql        表达式
     * @param dataset    当前 dataset 名。给 {@code null} 时只认带前缀的写法
     * @param knownFields 这个 dataset 的字段名。只返回这里面的 ——
     *                   不认识的名字可能是函数名或别名，误报会让血缘图变脏
     * @return 字段名（**不带 dataset 前缀**，调用方自己拼）
     */
    public static java.util.Set<String> referencedFields(
            String sql, String dataset, java.util.Set<String> knownFields) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        if (sql == null || sql.isBlank() || knownFields == null || knownFields.isEmpty()) {
            return out;
        }
        for (String f : knownFields) {
            String q = java.util.regex.Pattern.quote(f);
            // 带前缀：orders.amount
            if (dataset != null && !dataset.isBlank()) {
                if (java.util.regex.Pattern
                        .compile(java.util.regex.Pattern.quote(dataset) + "\\s*\\.\\s*" + q
                                + "(?![A-Za-z0-9_])")
                        .matcher(sql).find()) {
                    out.add(f);
                    continue;
                }
            }
            // 不带前缀：amount（但不匹配 orders.amount 里已经数过的那种，
            // 也不匹配 amount_total 这种更长的名字）
            if (java.util.regex.Pattern
                    .compile("(?<![.A-Za-z0-9_])" + q + "(?![A-Za-z0-9_])")
                    .matcher(sql).find()) {
                out.add(f);
            }
        }
        return out;
    }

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
