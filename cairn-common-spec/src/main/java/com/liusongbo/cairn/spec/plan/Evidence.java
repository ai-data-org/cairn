package com.liusongbo.cairn.spec.plan;

import java.util.List;

/**
 * 「这个数字为什么对」—— 编译期判定的可核对产物。
 *
 * <h2>它和 {@link QueryPlan} 有什么不同</h2>
 *
 * <p>{@link QueryPlan} 回答的是「这次查询读了什么」：哪些 dataset、走了哪些 join、
 * 是不是分治聚合。它是**审计对象**。
 *
 * <p>{@link Evidence} 回答的是「为什么这条 SQL 的结果是可信的」：每一条都是
 * 编译期**真的执行过**的一次判定，附带它当时的结论。它是**论据**。
 *
 * <h2>最关键的一条约束：不许有模板话术</h2>
 *
 * <p>每条 {@link Check} 必须对应编译期一个真实的判定分支 —— 也就是说，
 * 如果人为破坏那个条件，对应的 check 必须**消失或变成 false**。
 * 写死一句「已校验无放大」而不去真的看路径，比不写更糟：它看起来像证据，
 * 实际上是话术。这条约束靠测试钉住，不靠自觉。
 *
 * <h2>为什么不做成「一段自然语言」</h2>
 *
 * <p>自然语言没法被核对。上层（agent、界面）要能问「哪几条不成立」，
 * 所以 {@code ok} 是布尔值、{@code detail} 是这一条的具体依据。
 * 拼成人话是展示层的活，不是这里。
 *
 * @param path          指标所在的表、聚合方式、走到维度经过了哪些边
 * @param checks        逐条判定。空表示「这一层什么都没能证明」—— 那也如实说
 * @param rowScopes     生效的行级权限。**被收窄过要能看见**，否则用户以为看的是全量
 * @param aggregation   聚合层面的事实（分治聚合、粒度）
 * @param hierarchies    层级展开读的那几张表。**空表示这次没有层级筛选**
 */
public record Evidence(
        Path path,
        List<Check> checks,
        List<RowScopeNote> rowScopes,
        Aggregation aggregation,
        List<HierarchyExpansion> hierarchies
) {

    public Evidence {
        if (path == null) {
            throw new IllegalArgumentException("证据包必须说明路径");
        }
        checks = checks == null ? List.of() : List.copyOf(checks);
        rowScopes = rowScopes == null ? List.of() : List.copyOf(rowScopes);
        aggregation = aggregation == null ? Aggregation.none() : aggregation;
        hierarchies = hierarchies == null ? List.of() : List.copyOf(hierarchies);
    }

    /** 兼容构造器：没有层级展开。 */
    public Evidence(Path path, List<Check> checks, List<RowScopeNote> rowScopes,
                    Aggregation aggregation) {
        this(path, checks, rowScopes, aggregation, List.of());
    }

    /**
     * 一次层级展开读了什么。
     *
     * <p>**必须披露**：层级筛选会去读另一张表，而那张表的内容不完整时，
     * 查询不报错、只是数字偏小（ADR-0030 实测过：只存直接父子的闭包表
     * 让「d1 全树」从 210 变成 170）。用户看到「没有跨表 join」时，
     * 完全不会想到还有一个树在背后被读了。
     *
     * @param concept   层级概念名
     * @param direction SUBTREE / ANCESTORS
     * @param seed      起点值
     * @param source    实际读的那张表
     * @param viaClosure 走的是闭包表（true）还是递归 CTE（false）
     */
    public record HierarchyExpansion(String concept, String direction, String seed,
                                     String source, boolean viaClosure) {
        public HierarchyExpansion {
            if (concept == null || concept.isBlank()) {
                throw new IllegalArgumentException("层级展开必须说明是哪个概念");
            }
            if (source == null || source.isBlank()) {
                throw new IllegalArgumentException("层级展开必须说明读的是哪张表");
            }
        }
    }

    /** 有没有哪条判定不成立。 */
    public boolean allOk() {
        return checks.stream().allMatch(Check::ok);
    }

    /**
     * 一条判定。
     *
     * @param name   机器可读的判定名。**稳定**，调用方可以按它分支
     * @param ok     这条成立吗
     * @param detail 它凭什么成立 / 为什么不成立。给人看，但内容来自真实判定
     * @param kind   这条属于哪一类。区分「正确性证明」与「权限事实」——
     *               后者不成立不代表数字错，只代表看到的是收窄后的子集
     */
    public record Check(String name, boolean ok, String detail, Kind kind) {
        public Check {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("判定必须有名字 —— 匿名判定没法核对");
            }
            if (detail == null || detail.isBlank()) {
                throw new IllegalArgumentException(
                        "判定「" + name + "」必须说明依据。只有结论的证据不是证据");
            }
            kind = kind == null ? Kind.CORRECTNESS : kind;
        }

        public enum Kind {
            /** 「这条 SQL 的结果等于它声称的那个数」的依据。 */
            CORRECTNESS,
            /** 权限事实：数字对，但作用在一部分行上。 */
            SCOPE
        }
    }

    /**
     * 路径：从指标到它的聚合，再到维度所经的边。
     *
     * @param factDatasets 每个指标所在的表。分治聚合时会有多个
     * @param metrics      参与本次查询的指标名
     * @param joins        真实走过的边，含方向与基数
     */
    public record Path(
            List<String> metrics,
            List<String> factDatasets,
            List<QueryPlan.JoinStep> joins
    ) {
        public Path {
            metrics = metrics == null ? List.of() : List.copyOf(metrics);
            factDatasets = factDatasets == null ? List.of() : List.copyOf(factDatasets);
            joins = joins == null ? List.of() : List.copyOf(joins);
        }
    }

    /**
     * 生效中的行级收窄。
     *
     * <p>这条**必须出现在证据里**：用户拿到一个数字，以为那是全量，
     * 实际上是「你能看到的那些行」的汇总。两者的差别不该藏在策略配置里。
     *
     * @param dataset  哪张表
     * @param filters  条件的人话描述。空表示不限制
     * @param limited  是否真的被收窄了（{@code false} 表示不受限）
     */
    public record RowScopeNote(String dataset, List<String> filters, boolean limited) {
        public RowScopeNote {
            if (dataset == null || dataset.isBlank()) {
                throw new IllegalArgumentException("行级说明必须指明表");
            }
            filters = filters == null ? List.of() : List.copyOf(filters);
        }
    }

    /**
     * 聚合层面的事实。
     *
     * @param aggregateLocality 是否走了分治聚合 —— 多事实表时这是数字正确的前提
     * @param grain             实际生效的粒度
     * @param units             多少个聚合单元（每张事实表一个）
     */
    public record Aggregation(boolean aggregateLocality, String grain, int units) {
        public Aggregation {
            grain = grain == null || grain.isBlank() ? null : grain;
        }

        public static Aggregation none() {
            return new Aggregation(false, null, 0);
        }
    }
}
