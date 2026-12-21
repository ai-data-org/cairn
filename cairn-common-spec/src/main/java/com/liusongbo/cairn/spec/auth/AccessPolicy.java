package com.liusongbo.cairn.spec.auth;

import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.Metric;
import com.liusongbo.cairn.spec.model.SemanticModel;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 权限策略。**由接入方实现** —— Cairn 不知道你的组织架构。
 *
 * <h2>每个方法都必须给明确答案</h2>
 *
 * <p>没有「未实现」的返回值。一个方法返回什么，就决定了那个资源
 * 对当前主体是可见还是不可见。
 *
 * <p>如果实现方不确定，正确的做法是返回 {@code DENY} 或 {@link RowScope.Denied} ——
 * 见 ADR-0007 的默认拒绝原则。
 *
 * <h2>实现方需要注意</h2>
 *
 * <ul>
 *   <li>{@link #rowScope} 返回 {@link RowScope.Restricted} 时，
 *       条件的字段必须存在于模型里。字段拼错会在编译期报错（这是刻意的：
 *       静默变成一个永远不成立的过滤条件，等于「看不见任何人」，
 *       而用户会以为是数据问题）</li>
 *   <li>{@link #maskedFields} 返回的列不能同时用作分组维度 ——
 *       脱敏成 NULL 后再 GROUP BY 会让所有行塌成一组，
 *       等于泄露总行数。编译器会拒绝这种查询</li>
 * </ul>
 */
public interface AccessPolicy {

    /**
     * 能不能用这个指标。
     *
     * @param metric  指标。**不要假设它存在** —— 调用方在权限检查之前
     *                不做存在性判断（那会泄露存在性）
     */
    Verdict canUseMetric(Principal principal, SemanticModel model, Metric metric);

    /** 能不能用这张表。 */
    Verdict canUseDataset(Principal principal, SemanticModel model, Dataset dataset);

    /**
     * 能看到这张表里的哪些行。
     *
     * <p>**默认应当是 {@link RowScope.Denied}。** 返回 {@code Unrestricted}
     * 是一个有意的决定，不是省略的结果。
     *
     * <h2>按指标收窄：重载 {@link #rowScope(Principal, SemanticModel, Dataset, MetricContext)}</h2>
     *
     * <p>这个方法只有「表」这一层粒度，做不到「revenue 对所有地区开放、
     * margin 只开放华东」—— 同一张表上不同指标的可见行可以不同。
     *
     * <p>需要那种粒度时覆写带 {@link MetricContext} 的重载。**两者只能用一个**：
     * 编译器只调用带上下文的那一个，它的默认实现委托给本方法。
     * 同时覆写两个会让「哪个生效」变得依赖继承顺序，那是 bug 温床。
     */
    RowScope rowScope(Principal principal, SemanticModel model, Dataset dataset);

    /**
     * 能看到这张表里的哪些行 —— 带**本次查询的指标上下文**。
     *
     * <h2>什么时候需要覆写它</h2>
     *
     * <p>当同一张表上不同指标的可见范围不同时。典型场景：
     * 毛利率这类敏感指标只对某些地区开放，而营收对所有地区开放，
     * 但两者都读 {@code orders} 表。按表的粒度只能一刀切。
     *
     * <h2>语义：必须对本次查询的每个指标都成立</h2>
     *
     * <p>一个查询可能同时要 {@code revenue} 与 {@code margin}。
     * 返回的条件会限制这次查询读到的所有行，所以它必须是
     * <b>对每个指标都合法的收窄</b> —— 如果做不到，返回
     * {@link RowScope.Denied} 而不是只按宽松的那个指标返回。
     *
     * <p>拿不准时的正确做法是拒绝：那是可见的失败，而放行是不可见的越权。
     *
     * <h2>只在有指标读这张表时调用</h2>
     *
     * <p>表可能只提供维度（本次查询没有任何指标读它）。那时编译器会调用
     * {@link #rowScope(Principal, SemanticModel, Dataset)}，**不会**调用本方法。
     *
     * <p>这样规定是因为：若在「没有指标」时也调用本方法，策略会收到一个空
     * {@code metrics}，很容易被误读成「本次查询没有敏感指标，放行」——
     * 而实际上只是这张表没被指标读。让两种情形走不同入口，就不会混淆。
     *
     * @param metrics 本次查询要读这张表的指标。**不会为空**
     */
    default RowScope rowScope(Principal principal, SemanticModel model, Dataset dataset,
                              MetricContext metrics) {
        return rowScope(principal, model, dataset);
    }

    /**
     * 本次查询里读某张表的指标。
     *
     * @param metrics       指标名。不可变
     * @param definitions   指标定义，按名字可查。策略可能需要看表达式或可加性
     */
    record MetricContext(List<String> metrics, Map<String, Metric> definitions) {

        public MetricContext {
            metrics = metrics == null ? List.of() : List.copyOf(metrics);
            definitions = definitions == null ? Map.of() : Map.copyOf(definitions);
        }

        public static MetricContext empty() {
            return new MetricContext(List.of(), Map.of());
        }

        /** 本次查询是否包含某个指标。 */
        public boolean has(String metricName) {
            return metrics.contains(metricName);
        }
    }

    /**
     * 哪些列需要脱敏（渲染成 NULL）。
     *
     * <p>返回空集表示没有列需要脱敏。注意这与「能看全部列」是一回事 ——
     * 列级权限只有「可见 / 脱敏」两态，不需要第三态。
     *
     * <h2>按指标收窄：重载 {@link #maskedFields(Principal, SemanticModel, Dataset, MetricContext)}</h2>
     *
     * <p>这个方法只有「表」这一层粒度。若一列只在查询某类指标时才敏感
     * （例如成本列只在问毛利时脱敏），覆写带上下文的重载。规则与
     * {@link #rowScope(Principal, SemanticModel, Dataset, MetricContext)} 一致：
     * 默认委托、只在有指标读这张表时调用、两者只覆写一个。
     */
    default Set<String> maskedFields(Principal principal, SemanticModel model, Dataset dataset) {
        return Set.of();
    }

    /**
     * 哪些列需要脱敏 —— 带**本次查询的指标上下文**。
     *
     * <h2>语义：返回的是「本次查询要遮住的列」</h2>
     *
     * <p>与行级不同，列级的暴露面更广：被脱敏的列**既不能做分组维度，
     * 也不能做筛选条件**。后者是隐蔽的泄露 —— 列不出现，但反复筛不同的值、
     * 看返回行数就能反推出内容（见 {@link com.liusongbo.cairn.spec.plan.RejectionReason#MASKED_FILTER}）。
     *
     * <p>所以这里的判断要更保守：**拿不准就纳入脱敏**。多遮一列只会让
     * 某些查询被拒（可见、可修复）；少遮一列是静默的越权。
     *
     * <h2>只在有指标读这张表时调用</h2>
     *
     * <p>规则与行级一致：表只提供维度时走按表的重载，避免策略把空的
     * {@code metrics} 误读成「本次查询没有敏感指标」。
     *
     * @param metrics 本次查询要读这张表的指标。**不会为空**
     */
    default Set<String> maskedFields(Principal principal, SemanticModel model, Dataset dataset,
                                     MetricContext metrics) {
        return maskedFields(principal, model, dataset);
    }

    /** 判定结果。只有两态 —— 不带理由，理由会泄露资源是否存在。 */
    enum Verdict {
        ALLOW,
        DENY;

        public boolean allows() {
            return this == ALLOW;
        }
    }
}
