package com.liusongbo.cairn.spec.emit;

import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.ir.HierarchyBinding;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.ir.OrderBy;
import com.liusongbo.cairn.spec.ir.TimeGrain;
import com.liusongbo.cairn.spec.ir.TimeRange;
import com.liusongbo.cairn.spec.model.ExpressionInspector;
import com.liusongbo.cairn.spec.model.Field;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.plan.Plan;
import com.liusongbo.cairn.spec.plan.QueryBinder;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把 {@link Plan} 渲染成某个方言的 SQL。
 *
 * <h2>参数化是硬规则</h2>
 *
 * <p>只有<b>模型作者写的</b>表达式（字段的 {@code sql}、指标的 {@code expression}）
 * 原样进入 SQL —— 那是配置，不是输入。所有<b>调用方提供的</b>值
 * （筛选值）都以 {@code ?} 占位，值的绑定在 {@link RenderedSql#params()} 里。
 *
 * <h2>单事实与分治聚合是两条渲染路径</h2>
 *
 * <p>单事实：一张表 + 若干 join + group by。
 * 分治聚合：每个单元一个 CTE，各自 group by，然后按维度 join。
 * 后者的关键点是<b>指标不在同一个 SELECT 里出现</b>，所以它们不可能相乘。
 */
public final class SqlRenderer {

    private SqlRenderer() {
    }

    /**
     * 渲染。
     *
     * @param model   语义模型（取 dataset 的物理来源）
     * @param query   原始查询（取筛选与 limit）
     * @param plan    规划结果
     * @param dialect 目标方言
     */
    public static RenderedSql render(SemanticModel model, MetricQuery query,
                                     Plan plan, SqlDialect dialect) {
        return render(model, query, plan, dialect, com.liusongbo.cairn.spec.Cairn.AccessContext.unrestricted());
    }

    /**
     * 渲染，带权限上下文。
     *
     * <p>{@code access} 决定哪些列渲染成 NULL（脱敏）。行级过滤已经在
     * {@link com.liusongbo.cairn.spec.Cairn} 里 AND 进 query 了 —— 这里只管列级。
     *
     * <p>为什么不把行级也放这里：行级条件是调用方看不到的，
     * 必须与调用方的条件合并成同一个 WHERE；而列级只影响 SELECT 列表。
     * 分开处理，各自的正确性更容易论证。
     */
    public static RenderedSql render(SemanticModel model, MetricQuery query,
                                     Plan plan, SqlDialect dialect,
                                     com.liusongbo.cairn.spec.Cairn.AccessContext access) {
        return plan.aggregateLocality()
                ? renderAggregateLocality(model, query, plan, dialect, access)
                : renderSingle(model, query, plan, dialect, access);
    }

    // ────────────────────────────────────────────────────────────
    // 单事实
    // ────────────────────────────────────────────────────────────

    private static RenderedSql renderSingle(SemanticModel model, MetricQuery query,
                                            Plan plan, SqlDialect dialect,
                                            com.liusongbo.cairn.spec.Cairn.AccessContext access) {
        Plan.AggregationUnit unit = plan.units().get(0);
        List<Object> params = new ArrayList<>();

        // 表别名：每个 dataset 一个，稳定分配（按 join 顺序），保证同一份配置
        // 每次渲染出同样的 SQL —— 否则审计与回归测试都做不了。
        AliasMap aliases = new AliasMap(unit.factDataset());
        for (Plan.JoinStep j : plan.joins()) {
            ensureJoinAliases(aliases, model, j);
        }

        StringBuilder sql = new StringBuilder();
        sql.append("SELECT ");

        List<String> selectItems = new ArrayList<>();

        // 维度（先维度后指标：读结果时先看分组，再看数值）
        Map<String, String> dimExpressions = new LinkedHashMap<>();
        for (QueryBinder.BoundDimension d : unit.dimensions()) {
            // 脱敏列不能当维度：渲染成 NULL 再 GROUP BY 会让所有行塌成一组，
            // 调用方能从「一共几组」推测出总行量级。这是行级信息泄露。
            if (access.isMasked(d.dataset(), d.field().name())) {
                throw new MaskedDimensionException(d.dataset() + "." + d.field().name());
            }
            String expr = fieldExpr(model, d.dataset(), d.field(), d.role(), aliases, dialect);
            if (d.field().isTime() && query.grain().truncates()) {
                expr = dialect.dateTrunc(query.grain().name().toLowerCase(), expr);
            }
            String label = d.name();
            selectItems.add(expr + " AS " + dialect.quote(label));
            dimExpressions.put(label, expr);
        }

        // 指标
        for (QueryBinder.BoundMetric m : unit.metrics()) {
            selectItems.add(qualifyMetric(model, m, aliases, dialect, query.grain())
                    + " AS " + dialect.quote(m.name()));
        }
        sql.append(String.join(", ", selectItems));

        // FROM
        sql.append("\nFROM ").append(sourceOf(model, unit.factDataset()))
                .append(" ").append(dialect.quote(aliases.of(unit.factDataset())));

        // JOIN
        for (Plan.JoinStep j : plan.joins()) {
            appendJoin(sql, model, j, aliases, dialect);
        }

        // WHERE
        List<String> predicates = new ArrayList<>();
        appendFilters(query, model, aliases, dialect, predicates, params);
        appendTimeRange(query, model, aliases, dialect, predicates, params);
        if (!predicates.isEmpty()) {
            sql.append("\nWHERE ").append(String.join(" AND ", predicates));
        }

        // GROUP BY：按维度表达式分组，而不是按别名 ——
        // 某些库（尤其 Doris）在 GROUP BY 别名上有限制。
        if (!dimExpressions.isEmpty()) {
            sql.append("\nGROUP BY ").append(String.join(", ", dimExpressions.values()));
        }

        appendOrderBy(sql, query, dialect);

        if (query.limit() != null) {
            sql.append("\n").append(dialect.limitClause(query.limit()));
        }

        return new RenderedSql(sql.toString(), params);
    }

    // ────────────────────────────────────────────────────────────
    // 分治聚合
    // ────────────────────────────────────────────────────────────

    /**
     * 渲染分治聚合。
     *
     * <pre>
     * WITH c0 AS (SELECT dim_expr AS d, SUM(...) AS m FROM fact0 JOIN dims GROUP BY 1),
     *      c1 AS (SELECT dim_expr AS d, SUM(...) AS m FROM fact1 JOIN dims GROUP BY 1)
     * SELECT ...
     * </pre>
     *
     * <p>每个 CTE 只含自己事实表的指标。指标之间<b>在行级永不相遇</b>，
     * 所以不可能互相乘。
     */
    private static RenderedSql renderAggregateLocality(SemanticModel model, MetricQuery query,
                                                       Plan plan, SqlDialect dialect,
                                                       com.liusongbo.cairn.spec.Cairn.AccessContext access) {
        List<Object> params = new ArrayList<>();
        List<String> cteNames = new ArrayList<>();
        StringBuilder ctes = new StringBuilder();
        ctes.append("WITH ");

        // 共享的维度表达式列表（所有 CTE 用相同的维度定义）
        List<QueryBinder.BoundDimension> dims = plan.units().get(0).dimensions();

        for (int i = 0; i < plan.units().size(); i++) {
            Plan.AggregationUnit unit = plan.units().get(i);
            String cteName = "c" + i;
            cteNames.add(cteName);

            // 别名只按**本单元自己的 join**分配。用 plan.joins()(全局并集)
            // 会让这个 CTE 出现另一个事实的表别名，生成自连接。
            AliasMap aliases = new AliasMap(unit.factDataset());
            for (Plan.JoinStep j : unit.joins()) {
                ensureJoinAliases(aliases, model, j);
            }

            List<String> items = new ArrayList<>();
            for (QueryBinder.BoundDimension d : dims) {
                if (access.isMasked(d.dataset(), d.field().name())) {
                    throw new MaskedDimensionException(d.dataset() + "." + d.field().name());
                }
                String expr = fieldExpr(model, d.dataset(), d.field(), d.role(), aliases, dialect);
                if (d.field().isTime() && query.grain().truncates()) {
                    expr = dialect.dateTrunc(query.grain().name().toLowerCase(), expr);
                }
                items.add(expr + " AS " + dialect.quote(d.name()));
            }
            for (QueryBinder.BoundMetric m : unit.metrics()) {
                items.add(qualifyMetric(model, m, aliases, dialect, query.grain())
                        + " AS " + dialect.quote(m.name()));
            }

            if (i > 0) {
                ctes.append(", ");
            }
            ctes.append(cteName).append(" AS (SELECT ").append(String.join(", ", items))
                    .append(" FROM ").append(sourceOf(model, unit.factDataset()))
                    .append(" ").append(dialect.quote(aliases.of(unit.factDataset())));

            for (Plan.JoinStep j : unit.joins()) {
                appendJoin(ctes, model, j, aliases, dialect);
            }

            List<String> predicates = new ArrayList<>();
            appendFilters(query, model, aliases, dialect, predicates, params);
            appendTimeRange(query, model, aliases, dialect, predicates, params);
            if (!predicates.isEmpty()) {
                ctes.append(" WHERE ").append(String.join(" AND ", predicates));
            }
            if (!dims.isEmpty()) {
                List<String> groupBy = new ArrayList<>();
                for (QueryBinder.BoundDimension d : dims) {
                    String expr = fieldExpr(model, d.dataset(), d.field(), d.role(), aliases, dialect);
                    if (d.field().isTime() && query.grain().truncates()) {
                        expr = dialect.dateTrunc(query.grain().name().toLowerCase(), expr);
                    }
                    groupBy.add(expr);
                }
                ctes.append(" GROUP BY ").append(String.join(", ", groupBy));
            }
            ctes.append(")");
        }

        // 外层：把各 CTE 按维度 join 起来
        StringBuilder sql = new StringBuilder(ctes).append("\nSELECT ");

        List<String> outerItems = new ArrayList<>();
        for (QueryBinder.BoundDimension d : dims) {
            // 外层是 CTE 之间的 join，不需要再套一层引号：c0."region"
            outerItems.add("c0." + dialect.quote(d.name())
                    + " AS " + dialect.quote(d.name()));
        }
        for (int i = 0; i < plan.units().size(); i++) {
            for (QueryBinder.BoundMetric m : plan.units().get(i).metrics()) {
                outerItems.add("c" + i + "." + dialect.quote(m.name())
                        + " AS " + dialect.quote(m.name()));
            }
        }
        sql.append(String.join(", ", outerItems));
        // 第一个 CTE 不需要别名：FROM c0 就够了。再写 "c0 c0" 是冗余的，
        // 某些库（Oracle）甚至不接受同名别名。
        sql.append("\nFROM ").append(cteNames.get(0));

        for (int i = 1; i < cteNames.size(); i++) {
            String onClause;
            if (dims.isEmpty()) {
                // 没有维度：每张 CTE 只有一行，交叉连接
                onClause = "1=1";
            } else {
                List<String> conditions = new ArrayList<>();
                for (QueryBinder.BoundDimension d : dims) {
                    conditions.add("c0." + dialect.quote(d.name())
                            + " = c" + i + "." + dialect.quote(d.name()));
                }
                onClause = String.join(" AND ", conditions);
            }
            sql.append("\nLEFT JOIN ").append(cteNames.get(i)).append(" c").append(i)
                    .append(" ON ").append(onClause);
        }

        appendOrderBy(sql, query, dialect);

        if (query.limit() != null) {
            sql.append("\n").append(dialect.limitClause(query.limit()));
        }

        return new RenderedSql(sql.toString(), params);
    }

    // ────────────────────────────────────────────────────────────
    // 排序与时间范围
    // ────────────────────────────────────────────────────────────

    /**
     * ORDER BY 只按 SELECT 的输出别名排序。
     *
     * <p>规划器已经校验过排序字段是本次查询的指标名或 groupBy 的维度引用，
     * 它们都已经是 SELECT 的别名；引用别名而不是重写表达式，让四种渲染路径
     * （单表、分治聚合的外层）没有分歧，也不会在各库里被解释成别的意思。
     */
    private static void appendOrderBy(StringBuilder sql, MetricQuery query, SqlDialect dialect) {
        if (query.orderBy().isEmpty()) {
            return;
        }
        List<String> items = new ArrayList<>();
        for (OrderBy o : query.orderBy()) {
            items.add(dialect.quote(o.field()) + (o.direction() == OrderBy.Direction.DESC ? " DESC" : " ASC"));
        }
        sql.append("\nORDER BY ").append(String.join(", ", items));
    }

    /**
     * 时间范围谓词：半开区间 {@code [from, to)}。
     *
     * <p>参数化绑定。日期边界绑成 {@code java.sql.Date}，时间边界绑成
     * {@code java.sql.Timestamp} —— 直接用字符串会让各数据库按各自规则比较
     * （MySQL 隐式转换、PG 要求时间列与字符串可比较），日期与时间戳分开绑定
     * 才在三种方言上语义一致。
     */
    private static void appendTimeRange(MetricQuery query, SemanticModel model, AliasMap aliases,
                                        SqlDialect dialect, List<String> predicates,
                                        List<Object> params) {
        TimeRange tr = query.timeRange();
        if (tr == null) {
            return;
        }
        var lookup = model.lookupField(tr.field());
        if (!(lookup instanceof SemanticModel.FieldLookup.Found found)) {
            throw new IllegalStateException("时间范围字段未绑定：" + tr.field());
        }
        String col = fieldExpr(model, found.dataset(), found.field(), found.role(),
                aliases, dialect);
        if (tr.hasFrom()) {
            predicates.add(col + " >= " + dialect.placeholder());
            params.add(boundValue(tr.from()));
        }
        if (tr.hasTo()) {
            predicates.add(col + " < " + dialect.placeholder());
            params.add(boundValue(tr.to()));
        }
    }

    private static Object boundValue(String raw) {
        var dt = TimeRange.parseBound(raw);
        if (TimeRange.isDateOnly(raw)) {
            return java.sql.Date.valueOf(dt.toLocalDate());
        }
        return java.sql.Timestamp.valueOf(dt);
    }

    // ────────────────────────────────────────────────────────────
    // 公共件
    // ────────────────────────────────────────────────────────────

    /**
     * dataset 名 → 表别名。按需分配，顺序稳定。
     */
    /**
     * dataset → 别名。
     *
     * <h2>为什么要有「角色」这一维</h2>
     *
     * <p>普通关系里一个 dataset 只出现一次，别名就是 dataset 名的一对一映射。
     * 但自关联（{@code Dept.parent}）要求同一张表在 SQL 里出现**两次**，
     * 必须有第二个别名 —— 否则 {@code JOIN dept ON dept.parent_id = dept.id}
     * 是自比较，永远不成立。
     *
     * <p>见 ADR-0006：别名的键是 {@code (dataset, 角色)}，角色由关系名派生。
     * 这样审计时看到 {@code t1 JOIN t2} 能回答「t2 是什么角色」，
     * 而不是面对一个纯递增序号。
     */
    /** 用脱敏列做维度。由 {@link com.liusongbo.cairn.spec.Cairn} 转成 MASKED_DIMENSION 诊断。 */
    public static final class MaskedDimensionException extends RuntimeException {
        private final String field;

        public MaskedDimensionException(String field) {
            super("不能用脱敏列做分组维度：" + field);
            this.field = field;
        }

        public String field() {
            return field;
        }
    }

    private static final class AliasMap {

        /**
         * 一个别名槽位。
         *
         * @param dataset 哪张表
         * @param role    角色。{@code null} 表示「这张表唯一的那个实例」；
         *                自关联时是关系名派生的角色（如 {@code dept_parent.to}）
         */
        record Slot(String dataset, String role) {}

        private final Map<Slot, String> map = new LinkedHashMap<>();
        /** dataset → 已分配的别名个数。自关联时用来判断要不要第二个别名。 */
        private final Map<String, Integer> perDataset = new LinkedHashMap<>();

        AliasMap(String first) {
            if (first != null) {
                ensure(first);
            }
        }

        /** 分配「这张表唯一的那个实例」。重复调用是幂等的。 */
        void ensure(String dataset) {
            if (dataset == null) {
                return;
            }
            Slot s = new Slot(dataset, null);
            map.computeIfAbsent(s, k -> allocate(dataset));
        }

        /**
         * 分配一个带角色的实例。用于自关联。
         *
         * <p>第一次为某 dataset 调用带角色的版本时，如果它已经有「无角色」的槽位，
         * 直接把那个槽位**升级**成这个角色 —— 否则会多出一个没人引用的别名。
         */
        void ensureRole(String dataset, String role) {
            if (dataset == null || role == null) {
                return;
            }
            Slot s = new Slot(dataset, role);
            if (map.containsKey(s)) {
                return;
            }
            Slot unroled = new Slot(dataset, null);
            String existing = map.get(unroled);
            if (existing != null && perDataset.getOrDefault(dataset, 0) == 1) {
                // 还没被别的角色占用过：把这个无角色槽位改名成当前角色
                map.remove(unroled);
                map.put(s, existing);
                return;
            }
            map.put(s, allocate(dataset));
        }

        private String allocate(String dataset) {
            int n = perDataset.merge(dataset, 1, Integer::sum);
            // 第一个实例走全局序号；第二个起用 dataset 名 + 序号，
            // 让「同一张表出现两次」在 SQL 里一眼看得出来。
            return n == 1 ? "t" + (map.size() + 1) : dataset + "_" + n;
        }

        /**
         * 这张表**主实例**的别名。
         *
         * <h2>自关联时「主实例」是哪个</h2>
         *
         * <p>{@code FROM depts t1 LEFT JOIN depts depts_2 ON t1.parent_id = depts_2.dept_id}
         * 里，{@code t1} 是主实例（查询的起点），{@code depts_2} 是自关联的另一侧。
         *
         * <p>指标的表达式（{@code SUM(budget)}）作用于**主实例** ——
         * 因为它是 FROM 那张表。所以这里如果没有「无角色」槽位，
         * 就取**最先分配的那个**，而不是任取一个角色化槽位：
         * 角色化槽位里既有主实例（起点侧）也有另一侧，取错了会让
         * {@code SUM(budget)} 打到父部门上。
         */
        String of(String dataset) {
            String a = map.get(new Slot(dataset, null));
            if (a != null) {
                return a;
            }
            // 没有无角色槽位：按分配顺序取第一个属于这张表的
            return map.entrySet().stream()
                    .filter(e -> e.getKey().dataset().equals(dataset))
                    .map(Map.Entry::getValue)
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException(
                            "dataset 没有分配别名：" + dataset));
        }

        /** 指定角色的实例。找不到就退回唯一实例 —— 普通关系没有角色概念。 */
        String ofRole(String dataset, String role) {
            String a = map.get(new Slot(dataset, role));
            return a != null ? a : of(dataset);
        }
    }

    private static String sourceOf(SemanticModel model, String dataset) {
        return model.dataset(dataset)
                .map(d -> d.source())
                .orElseThrow(() -> new IllegalStateException("模型里没有 dataset：" + dataset));
    }

    /** 维度/筛选字段的物理表达式，带表别名。 */
    private static String fieldExpr(SemanticModel model, String dataset, Field field,
                                    String role, AliasMap aliases, SqlDialect dialect) {
        String alias = role == null ? aliases.of(dataset) : aliases.ofRole(dataset, role);
        // field.expression() 是模型作者写的物理列名（Ossie 里它指向 dataset 的 source）。
        // 简单列名加别名前缀；复杂表达式原样包起来。
        String expr = field.expression();
        if (isSimpleIdentifier(expr)) {
            return dialect.quote(alias) + "." + dialect.quote(expr);
        }
        return expr;
    }

    /**
     * 指标表达式加表别名。
     *
     * <p>dataset-scoped 指标的表达式里字段引用是**不带限定的**
     * （Ossie 规定它们解析到自己的 dataset）。所以要把里面的裸字段名
     * 替换成 {@code alias.field}。
     *
     * <p>这是个文本替换，不是语法分析。它只对「简单标识符」生效，
     * 复杂表达式的指标会在 M1 之后处理（见类的常量说明）。
     */
    private static String qualifyMetric(SemanticModel model, QueryBinder.BoundMetric metric,
                                        AliasMap aliases, SqlDialect dialect) {
        return qualifyMetric(model, metric, aliases, dialect, null);
    }

    /**
     * 同上，并处理时间粒度与窗口函数的冲突。
     *
     * <h2>为什么窗口子句也要截断</h2>
     *
     * <p>按月汇总时维度渲染成 {@code DATE_FORMAT(d, '%Y-%m-01')}，而窗口函数
     * 仍持有原始列 {@code ORDER BY d}。原始列没分组也不是聚合值 —— 真库拒绝：
     * {@code ERROR 1055 ... incompatible with sql_mode=only_full_group_by}。
     *
     * <p>把窗口里的时间列套上同一个截断即可（实测通过）。语义上也更对。
     * {@code grant} 为 null 时保持旧行为。
     */
    private static String qualifyMetric(SemanticModel model, QueryBinder.BoundMetric metric,
                                        AliasMap aliases, SqlDialect dialect,
                                        TimeGrain grain) {
        String expr = metric.expression();
        if (metric.dataset() == null) {
            // 跨表的模型级指标（表达式里引用了两张以上 dataset）。
            //
            // 这类指标在 Ossie 里写成 `sales.net_amount / inventory.waste_amount` ——
            // 前缀是 **dataset 名**，不是 SQL 里的表名。原样渲染出去会得到
            // `sales.net_amount`，而 FROM 里的表别名叫 t1 —— 真库报
            // Unknown column，且错误指向一个完全不存在的「sales」表。
            //
            // 所以要把每个出现过的 dataset 前缀换成它自己的别名。
            // 只替换 `dataset.` 这种带点的形态，避免把同名的列名也改掉。
            String out = expr;
            for (String ds : model.datasets().keySet()) {
                if (!ExpressionInspector.referencedDatasets(expr, java.util.Set.of(ds)).isEmpty()) {
                    out = out.replaceAll(
                            "(?<![\\w.])" + java.util.regex.Pattern.quote(ds) + "\\.",
                            java.util.regex.Matcher.quoteReplacement(dialect.quote(aliases.of(ds)) + "."));
                }
            }
            return out;
        }
        String alias = aliases.of(metric.dataset());
        var ds = model.dataset(metric.dataset()).orElse(null);
        if (ds == null) {
            return expr;
        }
        // 把裸字段名替换成 alias.field。按名字长度倒序替换，
        // 避免 qty 先被替换成 alias.qty 之后 quantity 又匹配到 qty。
        List<String> names = ds.fields().stream()
                .map(Field::expression)
                .filter(SqlRenderer::isSimpleIdentifier)
                .sorted((a, b) -> Integer.compare(b.length(), a.length()))
                .toList();
        // 时间字段的物理列名 —— groupBy 里出现的是它的截断形态
        java.util.Set<String> timeColumns = new java.util.LinkedHashSet<>();
        for (Field f : ds.fields()) {
            if (f.isTime() && isSimpleIdentifier(f.expression())) {
                timeColumns.add(f.expression());
            }
        }

        String out = expr;

        // 模型级指标里的 `dataset.column` 前缀要换成本表的别名。
        //
        // Ossie 允许模型级指标（写在顶层 metrics:）用 `sales.net_amount`
        // 这种**带 dataset 名前缀**的写法。那个前缀不是 SQL 表名，
        // 而 FROM 里这张表的别名叫 t1 —— 原样渲染出去，真库会报
        // `Unknown column 'sales.net_amount'`，错误还指向一张不存在的表。
        //
        // 必须在裸字段名替换**之前**做：否则 `net_amount` 会先被换成
        // `t1.net_amount`，前缀 `sales.` 就孤零零留在前面，替换规则匹配不上了。
        // 一次替换 `dataset.column` 整个形态，而不是只换前缀 ——
        // 只换前缀的话，后面的裸名替换会看到 `t1.net_amount`，
        // 而它的 lookbehind 禁止前面是标识符字符，就匹配不上了，
        // 结果留下 `t1.net_amount`（列名没引号）。
        if (!isSimpleIdentifier(expr)) {
            for (String n : names) {
                out = out.replaceAll(
                        "(?<![\\w.\"`])" + java.util.regex.Pattern.quote(metric.dataset() + "." + n)
                                + "(?![\\w\"`])",
                        java.util.regex.Matcher.quoteReplacement(
                                dialect.quote(alias) + "." + dialect.quote(n)));
            }
        }

        // 窗口子句里的时间列要套上与 GROUP BY 相同的截断，否则引用的是未分组的原始列。
        // **必须在别名替换之前做**：之后列名已变成 t1.d，再按裸列名找就找不到了，
        // 而按 t1. 前缀换又会把截断套到别名字符串上（生成 t1.DATE_FORMAT(...) 这种废 SQL）。
        if (grain != null && grain.truncates() && !timeColumns.isEmpty()) {
            out = com.liusongbo.cairn.spec.model.ExpressionInspector.rewriteWindowColumns(
                    out, timeColumns, col -> dialect.dateTrunc(
                            grain.name().toLowerCase(), dialect.quote(alias) + "." + dialect.quote(col)));
        }

        for (String n : names) {
            out = out.replaceAll(
                    "(?<![\\w.\"`])" + java.util.regex.Pattern.quote(n) + "(?![\\w\"`])",
                    java.util.regex.Matcher.quoteReplacement(dialect.quote(alias) + "." + dialect.quote(n)));
        }
        return out;
    }

    private static boolean isSimpleIdentifier(String s) {
        return s != null && s.matches("[A-Za-z_][A-Za-z0-9_]*");
    }

    /**
     * 为一步 join 分配两侧别名。
     *
     * <p>普通关系：两端各一个实例，用 {@code ensure}。
     * 自关联：同一张表要两个实例，用 {@code ensureRole}，角色由关系名派生（ADR-0006）。
     */
    private static void ensureJoinAliases(AliasMap aliases, SemanticModel model,
                                          Plan.JoinStep step) {
        var rel = findRelationship(model, step.relationship());
        boolean selfJoin = rel != null && rel.isSelfJoin();
        if (!selfJoin) {
            aliases.ensure(step.from());
            aliases.ensure(step.to());
            return;
        }
        String baseRel = stripReversed(step.relationship());
        // 起点是关系声明里的哪一侧？决定它拿 .from 还是 .to 角色
        boolean forward = rel.from().equals(step.from());
        aliases.ensureRole(step.from(), baseRel + (forward ? ".from" : ".to"));
        aliases.ensureRole(step.to(), baseRel + (forward ? ".to" : ".from"));
    }

    private static String stripReversed(String name) {
        String suffix = ":reversed";
        return name.endsWith(suffix) ? name.substring(0, name.length() - suffix.length()) : name;
    }

    private static void appendJoin(StringBuilder sql, SemanticModel model, Plan.JoinStep step,
                                   AliasMap aliases, SqlDialect dialect) {
        // INNER JOIN 是默认：ManyToOne 的语义下，left 侧每行最多匹配一行，
        // 用 INNER 会丢掉匹配不上的行。对「按维度分组」来说，
        // 匹配不上意味着维度缺失，丢掉或保留都改变结果 ——
        // 这里选 LEFT JOIN 保留事实行，让缺失维度显示为空。
        var relForAlias = findRelationship(model, step.relationship());
        boolean selfJoin = relForAlias != null && relForAlias.isSelfJoin();
        String toAlias;
        String fromAlias;
        if (selfJoin) {
            String baseRel = stripReversed(step.relationship());
            boolean fwd = relForAlias.from().equals(step.from());
            fromAlias = aliases.ofRole(step.from(), baseRel + (fwd ? ".from" : ".to"));
            toAlias = aliases.ofRole(step.to(), baseRel + (fwd ? ".to" : ".from"));
        } else {
            fromAlias = aliases.of(step.from());
            toAlias = aliases.of(step.to());
        }
        // LEFT vs INNER：
        //
        // 普通 join 用 LEFT —— 保留事实行，缺失维度显示为空，
        // 这样「按维度分组」不会因为维度缺失而丢数据。
        //
        // **自关联必须用 INNER**：它连的是「另一个实例的自己」，
        // 没有匹配意味着这个实体在自关联语义下不存在
        // （例如没有父部门的部门，按父部门分组时不该出现）。
        // 用 LEFT 会多出一行 NULL 分组，而且那一行还带着自己的 measure ——
        // 数字看着像真的，实际是「少了一层的总数」。
        sql.append(selfJoin ? "\nJOIN " : "\nLEFT JOIN ")
                .append(sourceOf(model, step.to()))
                .append(" ").append(dialect.quote(toAlias));

        // ON 条件来自 relationship 的连接字段。
        //
        // **按关系名查，不按端点查。** 同一对 dataset 之间可以有多条关系
        // （例如既按 region_code 连、又按 (region_code, country_code) 连）。
        // 只按端点取第一条的话，可能拼出漏列的错误 ON 条件 ——
        // 而那是合法 SQL，只是连错行。
        var rel = findRelationship(model, step.relationship());
        if (rel == null) {
            throw new IllegalStateException(
                    "规划结果引用了关系「" + step.relationship() + "」，但模型里没有它");
        }
        List<String> conditions = new ArrayList<>();
        boolean forward = rel.from().equals(step.from());
        var leftFields = forward ? rel.fromFields() : rel.toFields();
        var rightFields = forward ? rel.toFields() : rel.fromFields();
        for (int i = 0; i < leftFields.size(); i++) {
            conditions.add(dialect.quote(fromAlias) + "." + dialect.quote(leftFields.get(i))
                    + " = "
                    + dialect.quote(toAlias) + "." + dialect.quote(rightFields.get(i)));
        }
        sql.append(" ON ").append(String.join(" AND ", conditions));
    }

    /**
     * 按名字找关系。
     *
     * <p>反向边在 JoinGraph 里的名字带 {@code :reversed} 后缀（见 JoinGraph.of），
     * 这里要剥掉再找 —— 正向关系本身仍然按原名可取。
     */
    private static com.liusongbo.cairn.spec.model.Relationship findRelationship(
            SemanticModel model, String relationshipName) {
        String name = relationshipName.endsWith(":reversed")
                ? relationshipName.substring(0, relationshipName.length() - ":reversed".length())
                : relationshipName;
        for (var ds : model.datasets().keySet()) {
            for (var e : model.joinGraph().edgesFrom(ds)) {
                if (e.relationship().name().equals(name)) {
                    return e.relationship();
                }
            }
        }
        return null;
    }

    private static void appendFilters(MetricQuery query, SemanticModel model, AliasMap aliases,
                                      SqlDialect dialect, List<String> predicates, List<Object> params) {
        int ct = 0;
        for (Filter f : query.filters()) {
            var lookup = model.lookupField(f.field());
            if (!(lookup instanceof SemanticModel.FieldLookup.Found found)) {
                // 规划阶段已经校验过维度；筛选字段这里是二次防线。
                throw new IllegalStateException("筛选字段未绑定：" + f.field());
            }
            String col = fieldExpr(model, found.dataset(), found.field(), found.role(),
                    aliases, dialect);
            switch (f.operator()) {
                case IS_NULL -> predicates.add(col + " IS NULL");
                case IN_SUBTREE, IN_ANCESTORS -> {
                    // 编译期已经拒绝过「方言不支持」「概念没声明层级」等情况，
                    // 走到这里说明绑定一定解得出来。解不出来就是编译器 bug ——
                    // 宁可抛，也不要悄悄退化成「只匹配种子自己」。
                    var binding = HierarchyBinding.resolve(model,
                                    (Filter.Value.Hierarchy) f.value(), f.operator().name(),
                                    f.field())
                            .orElseThrow(() -> new IllegalStateException(
                                    "层级筛选未绑定：" + f.field() + " / " + f.operator()));
                    predicates.add(col + " IN "
                            + hierarchySubquery(params, binding, dialect, ct++));
                }
                case IN, NOT_IN -> {
                    if (!(f.value() instanceof Filter.Value.List list) || list.items().isEmpty()) {
                        throw new IllegalStateException("IN 需要非空列表：" + f.field());
                    }
                    List<String> marks = new ArrayList<>();
                    for (Filter.Value v : list.items()) {
                        marks.add(dialect.placeholder());
                        params.add(rawValue(v));
                    }
                    predicates.add(col + " " + f.operator().symbol() + " ("
                            + String.join(", ", marks) + ")");
                }
                case STARTS_WITH -> {
                    // 转义符用 '!' 而不是反斜杠：反斜杠在 MySQL（默认把 \ 当字符串转义）
                    // 与 PostgreSQL（standard_conforming_strings=on 时不转义）里的字面量
                    // 写法不同，`ESCAPE '\'` 在一边能跑、另一边语法错；'!' 两边一致。
                    List<Filter.Value> items = f.value() instanceof Filter.Value.List list
                            ? list.items() : List.of(f.value());
                    if (items.isEmpty()) {
                        throw new IllegalStateException("STARTS_WITH 需要非空列表：" + f.field());
                    }
                    List<String> likes = new ArrayList<>();
                    for (Filter.Value v : items) {
                        if (!(v instanceof Filter.Value.Text t)) {
                            throw new IllegalStateException(
                                    "STARTS_WITH 只接受文本值：" + f.field());
                        }
                        likes.add(col + " LIKE " + dialect.placeholder()
                                + " ESCAPE '" + LIKE_ESCAPE + "'");
                        params.add(escapeLike(t.value()) + "%");
                    }
                    predicates.add(likes.size() == 1
                            ? likes.get(0)
                            : "(" + String.join(" OR ", likes) + ")");
                }
                default -> {
                    predicates.add(col + " " + f.operator().symbol() + " " + dialect.placeholder());
                    params.add(rawValue(f.value()));
                }
            }
        }
    }

    /**
     * 一段层级闭包的递归 CTE，用作 {@code IN (...)} 的右侧。
     *
     * <h2>为什么只选出标识列、且必须用 {@code UNION}</h2>
     *
     * <p>递归 CTE 的终止条件是「这一轮没有产出新行」。用 {@code UNION ALL}
     * 的话，数据里只要有一个环（A 的父是 B、B 的父是 A，或者更常见的
     * 「自己指向自己」），这一轮就永远产出新行 —— 查询不会停，
     * 直到库的递归深度上限报错。
     *
     * <p>用 {@code UNION}（去重）时，环上的行第二轮就被去掉了，递归结束。
     * 实测 MySQL 8 / PG 17 在 {@code 1→2→3→1} 与自环上都能自然终止。
     *
     * <p>所以这里**不需要深度计数列**，也就没有「深度上限到了、悄悄截断」
     * 这个失败模式 —— 那正是 ADR-0013 当初担心的东西。真正的深链
     * （超过库的 {@code cte_max_recursion_depth}，MySQL 默认 1000）
     * 会让库**报错**，那是诚实的失败，不是错的数字。
     *
     * <h2>两个方向</h2>
     *
     * <p>子树：递归项用「子.父列 = 上轮的标识列」，只带标识列。
     * <p>祖先链：递归项用「父.标识列 = 上轮的父列」，所以要**带两列** ——
     * 只带标识列的话，第二轮就不知道该从谁的父往上走了。
     *
     * @param ct 本次渲染里的第几个层级 CTE。同一段 SQL 里可以有多个，
     *           名字必须不同 —— 虽然子查询作用域允许重名，但两个同名 CTE
     *           出现在一条 SQL 里，人读起来像是同一个东西
     */
    private static String hierarchySubquery(List<Object> params, HierarchyBinding b,
                                            SqlDialect dialect, int ct) {
        String tree = dialect.quote("cairn_tree_" + ct);
        String node = dialect.quote("cairn_n");
        String child = dialect.quote("cairn_c");
        String parent = dialect.quote("cairn_p");
        String rec = dialect.quote("cairn_t");
        String key = dialect.quote("cairn_key");
        String up = dialect.quote("cairn_up");
        String table = quoteQualified(dialect, b.table());
        String keyCol = dialect.quote(b.keyColumn());

        params.add(rawValue(b.seed()));

        // 有闭包表就用它：一次普通子查询，任何方言都能跑。
        // 列的角色按方向**对调** —— 子树是「从这个节点往下找后代」，
        // 祖先链是「从这个节点往上找祖先」。用同一列会得到相反方向的叶子集，
        // 而且它是个合法的小结果集，不会报错。
        if (b.usesClosure()) {
            var closure = b.closure();
            String anchor = b.direction() == HierarchyBinding.Direction.SUBTREE
                    ? closure.ancestorColumn() : closure.descendantColumn();
            String pick = b.direction() == HierarchyBinding.Direction.SUBTREE
                    ? closure.descendantColumn() : closure.ancestorColumn();
            return "(SELECT " + dialect.quote(pick)
                    + " FROM " + quoteQualified(dialect, closure.table())
                    + " WHERE " + dialect.quote(anchor) + " = " + dialect.placeholder() + ")";
        }

        if (b.direction() == HierarchyBinding.Direction.SUBTREE) {
            String parentCol = dialect.quote(b.parentColumn());
            return "(WITH RECURSIVE " + tree + "(" + key + ") AS ("
                    // 锚点：起点自己。它一定在结果里 —— 「技术体系下面的部门」
                    // 按常理包含技术体系自己。不含的话，筛一个叶子节点会得到空集，
                    // 而那看起来像是「这个部门下面没人」。
                    + " SELECT " + node + "." + keyCol
                    + " FROM " + table + " " + node
                    + " WHERE " + node + "." + keyCol + " = " + dialect.placeholder()
                    + " UNION"
                    // 递归项：所有父亲在上一轮里的节点
                    + " SELECT " + child + "." + keyCol
                    + " FROM " + table + " " + child
                    + " JOIN " + tree + " " + rec
                    + " ON " + child + "." + parentCol + " = " + rec + "." + key
                    + ") SELECT " + key + " FROM " + tree + ")";
        }

        String parentCol = dialect.quote(b.parentColumn());
        return "(WITH RECURSIVE " + tree + "(" + key + ", " + up + ") AS ("
                + " SELECT " + node + "." + keyCol + ", " + node + "." + parentCol
                + " FROM " + table + " " + node
                + " WHERE " + node + "." + keyCol + " = " + dialect.placeholder()
                + " UNION"
                + " SELECT " + parent + "." + keyCol + ", " + parent + "." + parentCol
                + " FROM " + table + " " + parent
                + " JOIN " + tree + " " + rec
                + " ON " + parent + "." + keyCol + " = " + rec + "." + up
                + ") SELECT " + key + " FROM " + tree + ")";
    }

    /**
     * 把 {@code dw.dim_depts} 这种带库/模式前缀的来源逐段加引号。
     *
     * <p>不整体加引号：那会变成一张名字里带点的表，库会报「表不存在」。
     */
    private static String quoteQualified(SqlDialect dialect, String source) {
        List<String> parts = new ArrayList<>();
        for (String p : source.split("\\.")) {
            parts.add(dialect.quote(p));
        }
        return String.join(".", parts);
    }

    /** LIKE 的转义符。见 {@link #appendFilters} 里 STARTS_WITH 分支的说明。 */
    private static final char LIKE_ESCAPE = '!';

    /** 把文本里的 LIKE 通配符与转义符本身转义，供 `LIKE ? ESCAPE '!'` 使用。 */
    private static String escapeLike(String raw) {
        StringBuilder sb = new StringBuilder(raw.length() + 8);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == LIKE_ESCAPE || c == '%' || c == '_') {
                sb.append(LIKE_ESCAPE);
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /** 把类型化的值转成 JDBC 能绑定的 Java 值。 */
    private static Object rawValue(Filter.Value v) {
        return switch (v) {
            case Filter.Value.Number n -> n.value();
            case Filter.Value.Text t -> t.value();
            case Filter.Value.Bool b -> b.value();
            case Filter.Value.Null ignored -> null;
            case Filter.Value.List l -> throw new IllegalStateException("列表不能直接绑定");
            // 层级值不是一个「能绑定的值」：它是一段递归 CTE 的种子，
            // 由 hierarchySubquery 取出 seed 再绑定。走到这里说明某处把
            // 整个 Hierarchy 当成普通值传了 —— 那是 bug，不是用户输入问题。
            case Filter.Value.Hierarchy h -> throw new IllegalStateException(
                    "层级值不能直接绑定，应先取出种子：" + h.concept());
        };
    }
}
