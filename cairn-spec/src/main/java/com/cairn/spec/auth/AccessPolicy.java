package com.cairn.spec.auth;

import com.cairn.spec.model.Dataset;
import com.cairn.spec.model.Metric;
import com.cairn.spec.model.SemanticModel;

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
     */
    RowScope rowScope(Principal principal, SemanticModel model, Dataset dataset);

    /**
     * 哪些列需要脱敏（渲染成 NULL）。
     *
     * <p>返回空集表示没有列需要脱敏。注意这与「能看全部列」是一回事 ——
     * 列级权限只有「可见 / 脱敏」两态，不需要第三态。
     */
    default Set<String> maskedFields(Principal principal, SemanticModel model, Dataset dataset) {
        return Set.of();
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
