package com.liusongbo.cairn.spec.ir;

import java.util.List;

/**
 * 一次指标查询：要哪些指标、按什么分组、带什么筛选。
 *
 * <h2>为什么是受限形状，而不是任意 SQL 组合</h2>
 *
 * <p>Ossie 定义了两个查询接口：relational（任意关系代数）与 wide-table
 * （只报指标 + 维度 + 筛选，由引擎选 join）。
 *
 * <p>Cairn 采用 wide-table 形状，因为<b>受限才可证明</b>。
 * relational 接口允许任意组合，那是给 BI 工具的通道，不是给 agent 的：
 * 组合越自由，能证明正确性的越少，而「证明不了就拒绝」在这个形状下才可执行。
 *
 * <p>这也意味着：用户问「按区域看保费和理赔数」时，如果他想要的是一个
 * 任意 SQL 都能跑的通道，Cairn 不是那个东西。它只回答能被证明的查询。
 */
public record MetricQuery(
        List<String> metrics,
        List<String> groupBy,
        List<Filter> filters,
        TimeGrain grain,
        TimeRange timeRange,
        List<OrderBy> orderBy,
        Integer limit
) {

    public MetricQuery {
        metrics = metrics == null ? List.of() : List.copyOf(metrics);
        groupBy = groupBy == null ? List.of() : List.copyOf(groupBy);
        filters = filters == null ? List.of() : List.copyOf(filters);
        grain = grain == null ? TimeGrain.DAY : grain;
        orderBy = orderBy == null ? List.of() : List.copyOf(orderBy);
        if (limit != null && limit <= 0) {
            throw new IllegalArgumentException("limit 必须为正：" + limit);
        }
    }

    /** 兼容构造器：没有时间范围与排序。 */
    public MetricQuery(List<String> metrics, List<String> groupBy, List<Filter> filters,
                       TimeGrain grain, Integer limit) {
        this(metrics, groupBy, filters, grain, null, List.of(), limit);
    }

    /** 最常用的构造：几个指标 + 几个维度。 */
    public static MetricQuery of(List<String> metrics, List<String> groupBy) {
        return new MetricQuery(metrics, groupBy, List.of(), TimeGrain.DAY, null, List.of(), null);
    }

    public static MetricQuery of(String metric) {
        return new MetricQuery(List.of(metric), List.of(), List.of(), TimeGrain.DAY, null, List.of(), null);
    }

    /** 没有任何指标时，这个查询不成立。由规划器转成 INVALID_QUERY。 */
    public boolean isEmpty() {
        return metrics.isEmpty();
    }
}
