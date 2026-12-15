package com.liusongbo.cairn.spec.plan;

import com.liusongbo.cairn.spec.model.Field;

import java.util.List;

/**
 * 物理计划：渲染器照着它出 SQL。
 *
 * <h2>为什么是「聚合单元」的列表，而不是一棵 SQL 树</h2>
 *
 * <p>单事实路径只有一个单元；分治聚合有多个单元，每个对应一个 CTE。
 * 用列表而不是树，是因为这两种情况的差异只在「几个单元、要不要 join 结果」，
 * 用树来表达反而要引入一个只有两个节点的分支类型。
 *
 * <p>代价是：更复杂的查询（子查询、窗口函数）将来可能需要真正的树。
 * 那时再引入，而不是现在为一个还没实现的功能预留结构。
 *
 * @param units             聚合单元。单事实时只有 1 个
 * @param joins             单元之间/单元到维度的 join
 * @param aggregateLocality 是否为分治聚合。审计时看这个就知道数字怎么来的
 * @param grain             时间粒度
 */
public record Plan(
        List<AggregationUnit> units,
        List<JoinStep> joins,
        boolean aggregateLocality,
        String grain
) {

    public Plan {
        units = units == null ? List.of() : List.copyOf(units);
        joins = joins == null ? List.of() : List.copyOf(joins);
        if (units.isEmpty()) {
            throw new IllegalArgumentException("计划至少要有一个聚合单元");
        }
    }

    /**
     * 一个聚合单元:在某张表的粒度上，用给定维度聚合给定指标。
     *
     * @param factDataset 聚合发生的表。null 表示没有指标（纯维度查询）
     */
    public record AggregationUnit(
            String factDataset,
            List<com.liusongbo.cairn.spec.plan.QueryBinder.BoundDimension> dimensions,
            List<com.liusongbo.cairn.spec.plan.QueryBinder.BoundMetric> metrics,
            /**
             * 这个单元自己的 join 步骤。**必须按单元分开** ——
             * 两个事实共用一份扁平列表，会让一个事实的 CTE 里出现另一个事实的边，
             * 表现是自连接（store_sales JOIN store_sales），数字直接翻倍。
             */
            List<JoinStep> joins
    ) {
        public AggregationUnit {
            dimensions = dimensions == null ? List.of() : List.copyOf(dimensions);
            metrics = metrics == null ? List.of() : List.copyOf(metrics);
            joins = joins == null ? List.of() : List.copyOf(joins);
        }

        public static AggregationUnit single(
                String factDataset,
                List<QueryBinder.BoundDimension> dims,
                List<QueryBinder.BoundMetric> metrics) {
            return new AggregationUnit(factDataset, dims, metrics, List.of());
        }

        public static AggregationUnit single(
                String factDataset,
                List<QueryBinder.BoundDimension> dims,
                List<QueryBinder.BoundMetric> metrics,
                List<JoinStep> joins) {
            return new AggregationUnit(factDataset, dims, metrics, joins);
        }
    }

    /**
     * 一步 join。
     *
     * @param from          起点 dataset
     * @param to            终点 dataset
     * @param relationship  用了哪条关系。
     *                      <b>必须有</b>——同一对 dataset 之间可以有多条关系
     *                      （例如既按 region_code 连、又按 (region_code, country_code) 连）。
     *                      只记端点的话，渲染器不知道该拼哪个 ON 条件，
     *                      而拼错的表现是「SQL 合法、连错行」
     * @param cardinality   这一步的实际基数。审计时看它就知道有没有放大风险
     */
    public record JoinStep(String from, String to, String relationship, String cardinality) {
        public JoinStep {
            if (from == null || to == null) {
                throw new IllegalArgumentException("join 步骤缺少端点");
            }
            if (relationship == null || relationship.isBlank()) {
                throw new IllegalArgumentException(
                        "join 步骤缺关系名 —— 同一对表之间可能有多条关系，只靠端点无法定位");
            }
        }

        /** 兼容构造器：用于不关心关系名的场景（测试与计划展示）。 */
        public JoinStep(String from, String to, String cardinality) {
            this(from, to, "<unspecified>", cardinality);
        }
    }
}
