package com.liusongbo.cairn.spec.plan;

import com.liusongbo.cairn.spec.ir.OrderBy;
import com.liusongbo.cairn.spec.ir.TimeRange;

import java.util.List;

/**
 * 生成这段 SQL 的依据。它是审计对象，也是「为什么这个数字可信」的证据。
 *
 * <p>放进 {@link CompileResult.Compiled} 而不是只记日志：调用方（尤其是 agent）
 * 需要能解释自己的答案来自哪里。
 *
 * @param datasets         实际读到的 dataset
 * @param joins            用到的 join 边，含方向与基数
 * @param aggregateLocality 是否走了分治聚合（各自预聚合后合并）
 * @param grain            实际生效的聚合粒度
 */
public record QueryPlan(
        List<DatasetAccess> datasets,
        List<JoinStep> joins,
        boolean aggregateLocality,
        String grain,
        List<OrderBy> orderBy,
        TimeRange timeRange
) {

    public QueryPlan {
        datasets = datasets == null ? List.of() : List.copyOf(datasets);
        joins = joins == null ? List.of() : List.copyOf(joins);
        orderBy = orderBy == null ? List.of() : List.copyOf(orderBy);
    }

    /** 兼容构造器：没有排序与时间范围。 */
    public QueryPlan(List<DatasetAccess> datasets, List<JoinStep> joins,
                     boolean aggregateLocality, String grain) {
        this(datasets, joins, aggregateLocality, grain, List.of(), null);
    }

    /**
     * 一个 dataset 被读到的原因。
     *
     * @param role 它在查询里扮演的角色
     */
    public record DatasetAccess(String dataset, String source, Role role) {
        public enum Role {
            /** 提供了被聚合的 measure。 */
            MEASURE_SOURCE,
            /** 提供了分组或筛选的维度。 */
            DIMENSION_SOURCE,
            /** 只是连接路径上的中间表。 */
            BRIDGE
        }
    }

    /**
     * 一步 join。
     *
     * @param cardinality 这一边走的方向上的实际基数 —— 审计时看这个就知道
     *                    有没有任何一步可能放大行数
     */
    public record JoinStep(
            String from,
            String to,
            String relationship,
            String cardinality
    ) {
        public JoinStep {
            if (from == null || to == null) {
                throw new IllegalArgumentException("join 步骤缺少端点");
            }
        }
    }
}
