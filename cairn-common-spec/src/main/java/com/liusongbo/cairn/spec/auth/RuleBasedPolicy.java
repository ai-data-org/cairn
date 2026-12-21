package com.liusongbo.cairn.spec.auth;

import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.Metric;
import com.liusongbo.cairn.spec.model.SemanticModel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 由声明式规则驱动的权限策略 —— 企业里真正能用的那个实现。
 *
 * <h2>为什么不是「写个 Java 类」</h2>
 *
 * <p>{@link AccessPolicy} 的注释写着「由接入方实现 —— Cairn 不知道你的
 * 组织架构」。这在接口层是对的，但在产品层是**不可交付的**：
 * 一家企业上线前要写 Java、编译、重新部署，才能改一条「华东销售只能看华东」。
 *
 * <p>所以提供这个实现：规则是**数据**（YAML），由运维在界面上配。
 * 想写 Java 仍然可以 —— 接口没变。
 *
 * <h2>默认拒绝</h2>
 *
 * <p>没有任何规则匹配 = 拒绝。这与 ADR-0007 一致：漏配的后果必须是
 * 可见的报错，而不是不可见的越权。
 *
 * <p>唯一的例外是 {@code default: allow} —— 它必须被**显式写出**，
 * 名字上就说明你在放开。这一点与 {@code Policies.open()} 的命名理由相同。
 *
 * <h2>规则的匹配顺序</h2>
 *
 * <p>**第一条命中的规则生效**，不是「最具体的生效」。
 * 后者需要定义「更具体」是什么（角色多的？表名精确的？），
 * 而任何定义都会在某些组合下反直觉。顺序匹配的规则简单、可预测、
 * 能在界面上按行号解释「为什么这条没生效」。
 */
public final class RuleBasedPolicy implements AccessPolicy {

    private final List<Rule> rules;
    /** 没有规则命中时的默认判定。默认 {@link Default#DENY}。 */
    private final Default fallback;

    public enum Default {
        /** 没有规则命中 → 拒绝。默认。 */
        DENY,
        /** 没有规则命中 → 放行。必须显式配置。 */
        ALLOW
    }

    public RuleBasedPolicy(List<Rule> rules, Default fallback) {
        this.rules = rules == null ? List.of() : List.copyOf(rules);
        this.fallback = fallback == null ? Default.DENY : fallback;
    }

    /** 空策略：全拒。等价于 {@link Policies#denyAll()}，但走同一套代码路径。 */
    public static RuleBasedPolicy empty() {
        return new RuleBasedPolicy(List.of(), Default.DENY);
    }

    public List<Rule> rules() {
        return rules;
    }

    public Default fallback() {
        return fallback;
    }

    // ────────────────────────────────────────────────────────
    // 规则
    // ────────────────────────────────────────────────────────

    /**
     * 一条规则。
     *
     * @param name      规则名。审计与界面用它说明「为什么放行/拒绝」
     * @param roles     匹配的角色。空集表示**所有人**（含匿名）
     * @param metric    匹配的指标名。{@code null} 表示任意
     * @param dataset   匹配的表名。{@code null} 表示任意
     * @param effect    允许还是拒绝
     * @param rows      行级条件。{@code null} 表示「不限」；
     *                  空列表非法（那是歧义，见 {@link RowScope}）
     * @param mask      需要脱敏的列（{@code dataset.field}）
     */
    public record Rule(
            String name,
            Set<String> roles,
            String metric,
            String dataset,
            Effect effect,
            List<RowFilter> rows,
            Set<String> mask
    ) {
        public Rule {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("规则必须有名字 —— 审计与界面要靠它说明原因");
            }
            roles = roles == null ? Set.of() : Set.copyOf(roles);
            rows = rows == null ? null : List.copyOf(rows);
            mask = mask == null ? Set.of() : Set.copyOf(mask);
            if (rows != null && rows.isEmpty()) {
                throw new IllegalArgumentException(
                        "规则「" + name + "」的 rows 是空列表 —— "
                                + "要看全部请省略 rows（null），要看不到请用 effect: deny");
            }
        }

        /** 这条规则能不能匹配这个主体。 */
        boolean matchesPrincipal(Principal p) {
            // 空 roles = 所有人。这是刻意的：最常见的规则是
            // 「这张表所有人都只能看本区域」，不该要求写一遍所有角色。
            return roles.isEmpty() || p.roles().stream().anyMatch(roles::contains);
        }

        /** 这条规则能不能匹配这个资源。 */
        boolean matchesResource(String metricName, String datasetName) {
            if (metric != null && !metric.equals(metricName)) {
                return false;
            }
            return dataset == null || dataset.equals(datasetName);
        }
    }

    public enum Effect {
        ALLOW,
        DENY
    }

    /**
     * 一条行级条件。
     *
     * <h2>为什么要能引用主体属性</h2>
     *
     * <p>「华东销售只能看华东的数据」里，{@code 华东} 不是常量 ——
     * 它来自这个人的属性。写成常量的话，每个区域都要一条规则。
     *
     * <p>所以值支持 {@code $attr.region} 这种形式：运行时从
     * {@link Principal#attrs()} 取值。取不到时**拒绝**（不是放行）——
     * 属性缺失的后果与「策略漏配」同类。
     *
     * @param field    模型里的字段全名（{@code customers.region}）
     * @param operator 比较符
     * @param value    字面量，或 {@code $attr.xxx} 形式的属性引用
     */
    public record RowFilter(String field, Filter.Operator operator, String value) {

        public RowFilter {
            if (field == null || field.isBlank()) {
                throw new IllegalArgumentException("行级条件缺字段");
            }
            if (operator == null) {
                throw new IllegalArgumentException("行级条件缺比较符：" + field);
            }
            if (operator.takesValue() && (value == null || value.isBlank())) {
                throw new IllegalArgumentException(
                        "比较符 " + operator + " 需要值：" + field);
            }
            if (!operator.takesValue() && value != null && !value.isBlank()) {
                throw new IllegalArgumentException(
                        "比较符 " + operator + " 不接受值：" + field);
            }
        }

        /** 这个值是不是主体属性引用。 */
        public boolean isAttrRef() {
            return value != null && value.startsWith("$attr.");
        }

        /** 属性名。{@code $attr.region} → {@code region}。非属性引用时为 null。 */
        public String attrName() {
            return isAttrRef() ? value.substring("$attr.".length()) : null;
        }

        /**
         * 用主体的属性解析成 {@link Filter}。
         *
         * <h2>多值属性（IAM 组织 / 兼岗）</h2>
         *
         * <p>IAM 映射进 {@code Principal.attrs} 的 {@code org_code_paths} /
         * {@code org_paths} 是按英文逗号拼接的多值。{@code IN} / {@code NOT_IN}
         * 与 {@code STARTS_WITH} 遇到 {@code $attr.xxx} 时按逗号拆开：
         *
         * <ul>
         *   <li>{@code IN} / {@code NOT_IN} → {@link Filter.Value.List}（单值也是
         *       1 元素列表，因为渲染器要求 IN 的右侧是列表）</li>
         *   <li>{@code STARTS_WITH} → 单个文本，或多个文本组成的列表
         *       （渲染成多个前缀的 OR）</li>
         * </ul>
         *
         * @return 解析结果。属性缺失、为空、或拆出来是空列表时返回 null ——
         *         调用方必须据此**拒绝**（空列表不能被当成「不过滤」）
         */
        public Filter resolve(Principal p) {
            if (operator == Filter.Operator.IS_NULL) {
                return new Filter(field, operator, new Filter.Value.Null());
            }
            boolean multiOp = operator == Filter.Operator.IN
                    || operator == Filter.Operator.NOT_IN;
            if (isAttrRef()) {
                String raw = p.attr(attrName());
                if (raw == null || raw.isBlank()) {
                    return null;
                }
                if (multiOp) {
                    // 属性值始终按文本比较：IAM 组织路径/编码是字符串，
                    // "001" 被转成数字会让 etc. 的比较语义悄悄变化
                    List<Filter.Value> items = new ArrayList<>();
                    for (String part : splitAttr(raw)) {
                        items.add(Filter.Value.text(part));
                    }
                    if (items.isEmpty()) {
                        return null;
                    }
                    return new Filter(field, operator, new Filter.Value.List(items));
                }
                if (operator == Filter.Operator.STARTS_WITH) {
                    List<String> parts = splitAttr(raw);
                    if (parts.isEmpty()) {
                        return null;
                    }
                    if (parts.size() == 1) {
                        return new Filter(field, operator, Filter.Value.text(parts.get(0)));
                    }
                    List<Filter.Value> items = new ArrayList<>(parts.size());
                    for (String part : parts) {
                        items.add(Filter.Value.text(part));
                    }
                    return new Filter(field, operator, new Filter.Value.List(items));
                }
                return new Filter(field, operator, Filter.Value.text(raw));
            }
            if (operator == Filter.Operator.STARTS_WITH) {
                // 前缀永远是文本：数字字面量交给 LIKE 在库之间行为不一致
                return new Filter(field, operator, Filter.Value.text(value));
            }
            if (multiOp) {
                // 字面量 IN 同样按逗号拆：`value: "华东,华南"` 是自然写法
                List<Filter.Value> items = new ArrayList<>();
                for (String part : splitAttr(value)) {
                    items.add(literal(part));
                }
                if (items.isEmpty()) {
                    return null;
                }
                return new Filter(field, operator, new Filter.Value.List(items));
            }
            return new Filter(field, operator, literal(value));
        }

        /** 按英文逗号拆多值属性，去空白、丢空项。空输入返回空列表。 */
        private static List<String> splitAttr(String raw) {
            if (raw == null || raw.isBlank()) {
                return List.of();
            }
            List<String> out = new ArrayList<>();
            for (String part : raw.split(",")) {
                String t = part.trim();
                if (!t.isEmpty()) {
                    out.add(t);
                }
            }
            return out;
        }

        /**
         * 字面量转值。
         *
         * <p>能当数字就用数字 —— 否则 {@code amount > "100"} 在多数库里
         * 会做字符串比较，结果与预期不同且不报错。
         */
        private static Filter.Value literal(String raw) {
            if (raw == null) {
                return new Filter.Value.Null();
            }
            String s = raw.trim();
            if ("true".equalsIgnoreCase(s) || "false".equalsIgnoreCase(s)) {
                return Filter.Value.bool(Boolean.parseBoolean(s));
            }
            try {
                return Filter.Value.number(Double.parseDouble(s));
            } catch (NumberFormatException e) {
                return Filter.Value.text(raw);
            }
        }
    }

    // ────────────────────────────────────────────────────────
    // AccessPolicy 实现
    // ────────────────────────────────────────────────────────

    /**
     * 能不能用这个指标。
     *
     * <h2>按表放行也放行它的指标</h2>
     *
     * <p>指标归属于某张表（{@link Metric#owner()}）。如果规则写的是
     * 「sales 能看 orders」，那么 orders 上的 revenue 显然也该能用 ——
     * 否则会出现「表能查、表上的指标不能查」这种没人能解释的状态。
     *
     * <p>顺序是：**先找按指标写的规则**（更具体），没有再看它所属的表。
     * 所以「表全开、但某个指标单独拒掉」是可表达的。
     */
    @Override
    public Verdict canUseMetric(Principal p, SemanticModel m, Metric metric) {
        Rule r = firstMetricMatch(p, metric.name(), null);
        if (r != null) {
            return r.effect() == Effect.ALLOW ? Verdict.ALLOW : Verdict.DENY;
        }
        // 没有专门针对这个指标的规则 —— 退到它所属表的规则
        if (metric.isDatasetScoped()) {
            // 表级规则的行级条件会在规划时落到这张表上 —— 所以「销售只能看
            // 华东的 revenue」是天然可表达的：放行指标，过滤由 rowScope 管。
            Rule byDataset = firstMatch(p, null, metric.owner());
            if (byDataset != null) {
                return byDataset.effect() == Effect.ALLOW ? Verdict.ALLOW : Verdict.DENY;
            }
        }
        return fallback == Default.ALLOW ? Verdict.ALLOW : Verdict.DENY;
    }

    @Override
    public Verdict canUseDataset(Principal p, SemanticModel m, Dataset d) {
        Rule r = firstMatch(p, null, d.name());
        if (r != null) {
            return r.effect() == Effect.ALLOW ? Verdict.ALLOW : Verdict.DENY;
        }
        return fallback == Default.ALLOW ? Verdict.ALLOW : Verdict.DENY;
    }

    @Override
    public RowScope rowScope(Principal p, SemanticModel m, Dataset d) {
        Rule r = firstMatch(p, null, d.name());
        if (r == null) {
            // 没有规则命中时，行级跟着 fallback 走。**不是**「没规则就放行」——
            // 那会让「对象级允许、行级忘了配」变成全表可见。
            return fallback == Default.ALLOW
                    ? new RowScope.Unrestricted()
                    : new RowScope.Denied();
        }
        if (r.effect() == Effect.DENY) {
            return new RowScope.Denied();
        }
        if (r.rows() == null) {
            return new RowScope.Unrestricted();
        }
        List<Filter> resolved = new ArrayList<>();
        for (RowFilter rf : r.rows()) {
            Filter f = rf.resolve(p);
            if (f == null) {
                // 属性缺失。**必须拒绝**：跳过这条条件等于放宽了范围，
                // 而用户会以为过滤生效了。
                return new RowScope.Denied();
            }
            resolved.add(f);
        }
        if (resolved.isEmpty()) {
            return new RowScope.Unrestricted();
        }
        return new RowScope.Restricted(resolved);
    }

    /**
     * 行级：带指标上下文。
     *
     * <p>规则可以同时写 metric 与 dataset。带上下文时，先找**同时匹配
     * 本次查询的任一指标 + 这张表**的规则 —— 那比只写表的规则更具体，
     * 也更容易解释（「margin 只对华东」）。
     *
     * <p>若命中的多条规则给出不同作用域，取**交集**（更严的那个）。
     * 理由：一个查询里同时问 revenue 与 margin 时，行必须同时满足两条，
     * 否则 margin 的数会算在用户本不该看到的行上。
     */
    @Override
    public RowScope rowScope(Principal p, SemanticModel m, Dataset d, MetricContext ctx) {
        // 先按「指标 + 表」找
        List<Rule> metricScoped = new ArrayList<>();
        for (String metricName : ctx.metrics()) {
            Rule r = firstMetricMatch(p, metricName, d.name());
            if (r != null) {
                metricScoped.add(r);
            }
        }
        if (metricScoped.isEmpty()) {
            return rowScope(p, m, d);
        }

        RowScope acc = null;
        for (Rule r : metricScoped) {
            RowScope s = scopeOfRule(p, r);
            acc = acc == null ? s : intersect(acc, s);
        }
        return acc == null ? new RowScope.Denied() : acc;
    }

    @Override
    public Set<String> maskedFields(Principal p, SemanticModel m, Dataset d) {
        Rule r = firstMatch(p, null, d.name());
        if (r == null || r.effect() == Effect.DENY) {
            // 被拒绝的表不需要脱敏 —— 整张表都不可见
            return Set.of();
        }
        return localNames(d, r.mask());
    }

    @Override
    public Set<String> maskedFields(Principal p, SemanticModel m, Dataset d, MetricContext ctx) {
        // 与行级同样的取舍：既看按表的规则，也看按指标的规则，取并集。
        // 脱敏**并集**而不是交集 —— 多遮一列只是被拒（可见、可修），
        // 少遮一列是静默越权。
        Set<String> out = new LinkedHashSet<>(maskedFields(p, m, d));
        for (String metricName : ctx.metrics()) {
            Rule r = firstMetricMatch(p, metricName, d.name());
            if (r != null && r.effect() == Effect.ALLOW) {
                out.addAll(localNames(d, r.mask()));
            }
        }
        return out;
    }

    /** 规则里写的 {@code dataset.field} 转成本表内的裸字段名。 */
    private static Set<String> localNames(Dataset d, Set<String> mask) {
        Set<String> out = new LinkedHashSet<>();
        for (String ref : mask) {
            // 允许写全名也允许写裸名 —— 运维不该被迫记住前缀
            int dot = ref.indexOf('.');
            String ds = dot < 0 ? d.name() : ref.substring(0, dot);
            String f = dot < 0 ? ref : ref.substring(dot + 1);
            if (ds.equals(d.name())) {
                out.add(f);
            }
        }
        return out;
    }

    private RowScope scopeOfRule(Principal p, Rule r) {
        if (r.effect() == Effect.DENY) {
            return new RowScope.Denied();
        }
        if (r.rows() == null) {
            return new RowScope.Unrestricted();
        }
        List<Filter> resolved = new ArrayList<>();
        for (RowFilter rf : r.rows()) {
            Filter f = rf.resolve(p);
            if (f == null) {
                return new RowScope.Denied();
            }
            resolved.add(f);
        }
        return resolved.isEmpty()
                ? new RowScope.Unrestricted()
                : new RowScope.Restricted(resolved);
    }

    /**
     * 两个作用域取交集。
     *
     * <p>规则简单：任一方 Denied → Denied；任一方 Unrestricted → 另一方；
     * 两个 Restricted → 条件合并（AND）。
     */
    private static RowScope intersect(RowScope a, RowScope b) {
        if (a.deniesEverything() || b.deniesEverything()) {
            return new RowScope.Denied();
        }
        if (a instanceof RowScope.Unrestricted) {
            return b;
        }
        if (b instanceof RowScope.Unrestricted) {
            return a;
        }
        List<Filter> merged = new ArrayList<>(
                ((RowScope.Restricted) a).filters());
        merged.addAll(((RowScope.Restricted) b).filters());
        return new RowScope.Restricted(merged);
    }

    /**
     * 第一条命中的规则。
     *
     * @param metricName null 表示「不按指标匹配」—— 只看 dataset 规则
     * @param datasetName null 表示「不按表匹配」—— 只看 metric 规则
     */
    private Rule firstMatch(Principal p, String metricName, String datasetName) {
        for (Rule r : rules) {
            if (!r.matchesPrincipal(p)) {
                continue;
            }
            if (!r.matchesResource(metricName, datasetName)) {
                continue;
            }
            // 调用方只想按表匹配时（datasetName != null 且 metricName == null），
            // 带 metric 的规则不该命中 —— 它是更具体的规则，留给带上下文的入口。
            if (metricName == null && r.metric() != null) {
                continue;
            }
            return r;
        }
        return null;
    }

    /**
     * 第一条**带指标**的命中规则。
     *
     * <p>不能直接用 {@link #firstMatch} —— 它会把「只写 dataset」的表级规则
     * 也当成命中，于是指标级规则永远轮不到。那会让「问毛利时遮金额」
     * 这条规则静默失效，而**少遮一列正是静默越权**。
     */
    private Rule firstMetricMatch(Principal p, String metricName, String datasetName) {
        for (Rule r : rules) {
            if (r.metric() == null) {
                continue;
            }
            if (!r.matchesPrincipal(p)) {
                continue;
            }
            if (!r.matchesResource(metricName, datasetName)) {
                continue;
            }
            return r;
        }
        return null;
    }

    // ────────────────────────────────────────────────────────
    // 诊断：为什么这个主体被拒
    // ────────────────────────────────────────────────────────

    /**
     * 解释一个主体的某个资源判定。
     *
     * <p>界面与审计用它回答「为什么我看不到」。没有它的话，用户只能
     * 看到 FORBIDDEN，然后来问运维，而运维要去读 YAML 猜。
     */
    public String explain(Principal p, String metricName, String datasetName) {
        Rule r = firstMatch(p, metricName, datasetName);
        if (r == null) {
            return fallback == Default.DENY
                    ? "没有任何规则匹配「" + describe(metricName, datasetName)
                            + "」，默认拒绝"
                    : "没有规则匹配，按 default: allow 放行";
        }
        return "命中规则「" + r.name() + "」→ " + r.effect();
    }

    private static String describe(String metric, String dataset) {
        if (metric != null && dataset != null) {
            return "指标 " + metric + " / 表 " + dataset;
        }
        return metric != null ? "指标 " + metric : "表 " + dataset;
    }

    // ────────────────────────────────────────────────────────
    // 诊断：哪些规则永远不会生效
    // ────────────────────────────────────────────────────────

    /**
     * 找出**被前面的规则完全挡住、永远不会命中**的规则名。
     *
     * <h2>为什么必须报出来</h2>
     *
     * <p>匹配是「第一条命中的生效」。于是这种写法是完全合法的：
     *
     * <pre>
     *   - name: 销售能看 orders
     *     roles: [sales]
     *     dataset: orders
     *     effect: allow
     *   - name: 销售看不到金额
     *     roles: [sales]
     *     dataset: orders
     *     effect: allow
     *     mask: [amount]
     * </pre>
     *
     * <p>第二条**永远轮不到** —— 第一条已经把 (sales, orders) 吃掉了。
     * 结果是金额根本没被遮，而写策略的人以为遮了。
     * 这是静默越权，靠试算也发现不了（试算看的是第一条的结果）。
     *
     * <p>正确的写法是把 mask 与 rows 写在**同一条**规则里。
     *
     * <p>这里只做保守判定：前面的规则在同一通道（都按指标或都按表）、
     * 角色是超集、资源范围覆盖时，才算挡住。报出来的都是真挡住的，
     * 宁可漏报也不误报 —— 误报会让人开始无视这个警告。
     */
    public List<String> shadowedRules() {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < rules.size(); i++) {
            Rule r = rules.get(i);
            for (int j = 0; j < i; j++) {
                if (shadows(rules.get(j), r)) {
                    out.add(r.name());
                    break;
                }
            }
        }
        return out;
    }

    private static boolean shadows(Rule earlier, Rule later) {
        // 通道必须一致：按表的匹配不会命中带 metric 的规则，反之亦然
        boolean earlierIsMetric = earlier.metric() != null;
        boolean laterIsMetric = later.metric() != null;
        if (earlierIsMetric != laterIsMetric) {
            return false;
        }
        if (earlierIsMetric && !earlier.metric().equals(later.metric())) {
            return false;
        }
        // 角色：前者必须覆盖后者的所有角色（空 = 所有人）
        if (!earlier.roles().isEmpty()) {
            if (later.roles().isEmpty() || !earlier.roles().containsAll(later.roles())) {
                return false;
            }
        }
        // 资源：前者的 dataset 为 null 时匹配所有表
        return earlier.dataset() == null || earlier.dataset().equals(later.dataset());
    }

    // ────────────────────────────────────────────────────────
    // 序列化（供界面读写）
    // ────────────────────────────────────────────────────────

    /** 转成可以存库 / 给界面编辑的形状。 */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("default", fallback == Default.ALLOW ? "allow" : "deny");
        List<Map<String, Object>> rs = new ArrayList<>();
        for (Rule r : rules) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("name", r.name());
            o.put("roles", sorted(r.roles));
            o.put("effect", r.effect().name().toLowerCase());
            if (r.metric() != null) {
                o.put("metric", r.metric());
            }
            if (r.dataset() != null) {
                o.put("dataset", r.dataset());
            }
            if (r.rows() != null) {
                List<Map<String, Object>> rows = new ArrayList<>();
                for (RowFilter rf : r.rows()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("field", rf.field());
                    row.put("operator", rf.operator().name());
                    if (rf.value() != null) {
                        row.put("value", rf.value());
                    }
                    rows.add(row);
                }
                o.put("rows", rows);
            }
            if (!r.mask().isEmpty()) {
                o.put("mask", sorted(r.mask()));
            }
            rs.add(o);
        }
        out.put("rules", rs);
        return out;
    }

    /** 有序列表 —— 界面上每次刷新的顺序要稳定，否则编辑时行会跳。 */
    private static List<String> sorted(Set<String> values) {
        List<String> out = new ArrayList<>(values);
        out.sort(java.util.Comparator.naturalOrder());
        return out;
    }
}
