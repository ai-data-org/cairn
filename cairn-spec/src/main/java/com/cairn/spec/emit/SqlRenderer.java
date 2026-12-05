package com.cairn.spec.emit;

import com.cairn.spec.ir.Filter;
import com.cairn.spec.ir.MetricQuery;
import com.cairn.spec.ir.TimeGrain;
import com.cairn.spec.model.Field;
import com.cairn.spec.model.SemanticModel;
import com.cairn.spec.plan.Plan;
import com.cairn.spec.plan.QueryBinder;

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
        if (query.limit() != null) {
            // 分治聚合加 LIMIT 需要包一层外层 SELECT，和单事实的 limit 位置不同。
            // 第一版两种路径都支持，但都限制在同样语义：限制最终结果行数。
        }
        return plan.aggregateLocality()
                ? renderAggregateLocality(model, query, plan, dialect)
                : renderSingle(model, query, plan, dialect);
    }

    // ────────────────────────────────────────────────────────────
    // 单事实
    // ────────────────────────────────────────────────────────────

    private static RenderedSql renderSingle(SemanticModel model, MetricQuery query,
                                            Plan plan, SqlDialect dialect) {
        Plan.AggregationUnit unit = plan.units().get(0);
        List<Object> params = new ArrayList<>();

        // 表别名：每个 dataset 一个，稳定分配（按 join 顺序），保证同一份配置
        // 每次渲染出同样的 SQL —— 否则审计与回归测试都做不了。
        AliasMap aliases = new AliasMap(unit.factDataset());
        for (Plan.JoinStep j : plan.joins()) {
            aliases.ensure(j.from());
            aliases.ensure(j.to());
        }

        StringBuilder sql = new StringBuilder();
        sql.append("SELECT ");

        List<String> selectItems = new ArrayList<>();

        // 维度（先维度后指标：读结果时先看分组，再看数值）
        Map<String, String> dimExpressions = new LinkedHashMap<>();
        for (QueryBinder.BoundDimension d : unit.dimensions()) {
            String expr = fieldExpr(model, d.dataset(), d.field(), aliases, dialect);
            if (d.field().isTime() && query.grain().truncates()) {
                expr = dialect.dateTrunc(query.grain().name().toLowerCase(), expr);
            }
            String label = d.name();
            selectItems.add(expr + " AS " + dialect.quote(label));
            dimExpressions.put(label, expr);
        }

        // 指标
        for (QueryBinder.BoundMetric m : unit.metrics()) {
            selectItems.add(qualifyMetric(model, m, aliases, dialect)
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
        if (!predicates.isEmpty()) {
            sql.append("\nWHERE ").append(String.join(" AND ", predicates));
        }

        // GROUP BY：按维度表达式分组，而不是按别名 ——
        // 某些库（尤其 Doris）在 GROUP BY 别名上有限制。
        if (!dimExpressions.isEmpty()) {
            sql.append("\nGROUP BY ").append(String.join(", ", dimExpressions.values()));
        }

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
                                                       Plan plan, SqlDialect dialect) {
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
                aliases.ensure(j.from());
                aliases.ensure(j.to());
            }

            List<String> items = new ArrayList<>();
            for (QueryBinder.BoundDimension d : dims) {
                String expr = fieldExpr(model, d.dataset(), d.field(), aliases, dialect);
                if (d.field().isTime() && query.grain().truncates()) {
                    expr = dialect.dateTrunc(query.grain().name().toLowerCase(), expr);
                }
                items.add(expr + " AS " + dialect.quote(d.name()));
            }
            for (QueryBinder.BoundMetric m : unit.metrics()) {
                items.add(qualifyMetric(model, m, aliases, dialect)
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
            if (!predicates.isEmpty()) {
                ctes.append(" WHERE ").append(String.join(" AND ", predicates));
            }
            if (!dims.isEmpty()) {
                List<String> groupBy = new ArrayList<>();
                for (QueryBinder.BoundDimension d : dims) {
                    String expr = fieldExpr(model, d.dataset(), d.field(), aliases, dialect);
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

        if (query.limit() != null) {
            sql.append("\n").append(dialect.limitClause(query.limit()));
        }

        return new RenderedSql(sql.toString(), params);
    }

    private static Set<String> dimDatasets(List<QueryBinder.BoundDimension> dims) {
        Set<String> out = new LinkedHashSet<>();
        for (QueryBinder.BoundDimension d : dims) {
            out.add(d.dataset());
        }
        return out;
    }

    // ────────────────────────────────────────────────────────────
    // 公共件
    // ────────────────────────────────────────────────────────────

    /**
     * dataset 名 → 表别名。按需分配，顺序稳定。
     */
    private static final class AliasMap {
        private final Map<String, String> map = new LinkedHashMap<>();

        AliasMap(String first) {
            if (first != null) {
                ensure(first);
            }
        }

        void ensure(String dataset) {
            if (dataset != null) {
                map.computeIfAbsent(dataset, k -> "t" + (map.size() + 1));
            }
        }

        String of(String dataset) {
            String a = map.get(dataset);
            if (a == null) {
                throw new IllegalStateException("dataset 没有分配别名：" + dataset);
            }
            return a;
        }
    }

    private static String sourceOf(SemanticModel model, String dataset) {
        return model.dataset(dataset)
                .map(d -> d.source())
                .orElseThrow(() -> new IllegalStateException("模型里没有 dataset：" + dataset));
    }

    /** 维度/筛选字段的物理表达式，带表别名。 */
    private static String fieldExpr(SemanticModel model, String dataset, Field field,
                                    AliasMap aliases, SqlDialect dialect) {
        String alias = aliases.of(dataset);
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
        String expr = metric.expression();
        if (metric.dataset() == null) {
            return expr;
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
        String out = expr;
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

    private static void appendJoin(StringBuilder sql, SemanticModel model, Plan.JoinStep step,
                                   AliasMap aliases, SqlDialect dialect) {
        // INNER JOIN 是默认：ManyToOne 的语义下，left 侧每行最多匹配一行，
        // 用 INNER 会丢掉匹配不上的行。对「按维度分组」来说，
        // 匹配不上意味着维度缺失，丢掉或保留都改变结果 ——
        // 这里选 LEFT JOIN 保留事实行，让缺失维度显示为空。
        sql.append("\nLEFT JOIN ").append(sourceOf(model, step.to()))
                .append(" ").append(dialect.quote(aliases.of(step.to())));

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
            conditions.add(dialect.quote(aliases.of(step.from())) + "."
                    + dialect.quote(leftFields.get(i)) + " = "
                    + dialect.quote(aliases.of(step.to())) + "."
                    + dialect.quote(rightFields.get(i)));
        }
        sql.append(" ON ").append(String.join(" AND ", conditions));
    }

    /**
     * 按名字找关系。
     *
     * <p>反向边在 JoinGraph 里的名字带 {@code :reversed} 后缀（见 JoinGraph.of），
     * 这里要剥掉再找 —— 正向关系本身仍然按原名可取。
     */
    private static com.cairn.spec.model.Relationship findRelationship(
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
        for (Filter f : query.filters()) {
            var lookup = model.lookupField(f.field());
            if (!(lookup instanceof SemanticModel.FieldLookup.Found found)) {
                // 规划阶段已经校验过维度；筛选字段这里是二次防线。
                throw new IllegalStateException("筛选字段未绑定：" + f.field());
            }
            String col = fieldExpr(model, found.dataset(), found.field(), aliases, dialect);
            switch (f.operator()) {
                case IS_NULL -> predicates.add(col + " IS NULL");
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
                default -> {
                    predicates.add(col + " " + f.operator().symbol() + " " + dialect.placeholder());
                    params.add(rawValue(f.value()));
                }
            }
        }
    }

    /** 把类型化的值转成 JDBC 能绑定的 Java 值。 */
    private static Object rawValue(Filter.Value v) {
        return switch (v) {
            case Filter.Value.Number n -> n.value();
            case Filter.Value.Text t -> t.value();
            case Filter.Value.Bool b -> b.value();
            case Filter.Value.Null ignored -> null;
            case Filter.Value.List l -> throw new IllegalStateException("列表不能直接绑定");
        };
    }
}
