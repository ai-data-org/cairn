package com.liusongbo.cairn.spec.plan;

import java.util.List;

/**
 * 为什么拒绝编译一个查询。
 *
 * <h2>拒绝不是异常</h2>
 *
 * <p>「证明不了正确」是这个项目里**正常且预期的结果**，不是一个错误路径。
 * 它必须能被程序化地判断、能有结构化的说明、能一次报告多个。
 * 所以它是枚举 + 返回值，不是 exception。
 *
 * <h2>每个原因都要给人能行动的下一步</h2>
 *
 * <p>「查询不支持」是没用的提示。用户需要知道：错在哪、为什么、以及怎么改。
 * 所以每个原因都带一个 {@link #suggestion()} 模板 ——
 * 编译器在构造 {@link com.liusongbo.cairn.spec.plan.CompileResult.Rejected} 时填入具体信息。
 */
public enum RejectionReason {

    /**
     * 引用了模型里不存在的指标或字段。
     *
     * <p>提示里会附上最相近的名字 —— 拼写错误是这种情况的绝大多数成因，
     * 而「没有这个指标」本身不告诉用户他打错了一个字母。
     */
    UNKNOWN_REFERENCE(true, FixableBy.AGENT),

    /**
     * 同一个名字在多处有定义，无法确定指哪一个。
     *
     * <p><strong>不能任选一个。</strong>猜错的后果是聚合打到错误的数据上，
     * 返回一个合理但错误的数字。必须由模型配置或调用方用全名消歧。
     */
    AMBIGUOUS_FIELD(true, FixableBy.AGENT),

    /**
     * 为了聚合必须走一条会放大行数的 join，聚合结果会重复计算。
     *
     * <p>这是 fan trap。触发条件：聚合发生在一次一对多 join 之后，
     * 且被聚合的 measure 属于被展开的那一侧。
     *
     * <p>提示里会给出重复倍数（若能算出来），以及分开查的替代方案。
     */
    UNSAFE_FANOUT(true, FixableBy.AGENT),

    /**
     * 需要把两个独立的事实表在同一个查询里聚合，而它们之间没有安全的共享粒度。
     *
     * <p>这是 chasm trap。与 {@link #UNSAFE_FANOUT} 的区别：
     * fan-out 是「一条路径上聚合位置错了」，chasm 是「两条路径根本不该在行级相遇」。
     *
     * <p>正常情况这个场景会走分治聚合（各自 CTE 预聚合后合并），
     * 只有在无法构造共享粒度时才会拒绝。
     */
    CHASM_TRAP(true, FixableBy.AGENT),

    /**
     * measure 声明为不可加，却被要求跨粒度合并。
     *
     * <p>例如 {@code COUNT(DISTINCT user_id)} 不能先按天聚合再求和。
     * 这种指标只能在其原生粒度上回答。
     */
    NON_ADDITIVE_MEASURE(true, FixableBy.AGENT),

    /**
     * 本体约束与查询条件冲突。
     *
     * <p>例如本体声明 {@code Amount > 0}，而查询筛选 {@code amount < 0}。
     * 这种查询本身没有意义，执行它只会返回空集或错误数据。
     */
    CONSTRAINT_VIOLATED(true, FixableBy.AGENT),

    /**
     * 关系边没有声明基数，无法证明聚合正确。
     *
     * <p>这是**模型配置问题**，不是查询问题。提示会指向具体是哪条关系缺基数。
     */
    MISSING_CARDINALITY(true, FixableBy.MODEL_AUTHOR),

    /**
     * 关系图里连不到目标 dataset。
     *
     * <p>没有路径，就没有正确性可谈。
     */
    UNREACHABLE(true, FixableBy.MODEL_AUTHOR),

    /**
     * 无权访问请求的指标或字段。
     *
     * <p>权限在编译期生效。注意这个原因对外要**不泄漏存在性**：
     * 对无权限的资源返回 FORBIDDEN，与资源不存在返回的 UNKNOWN_REFERENCE
     * 在措辞上要区分开，但都不能透露具体内容。
     */
    FORBIDDEN(false, FixableBy.ADMIN),

    /**
     * 权限要求的行级过滤字段在模型里不存在。
     *
     * <p>这是**策略配置问题**，不是查询问题。必须拒绝而不是跳过 ——
     * 跳过等于「没有过滤」，也就是全部放行。
     */
    POLICY_MISCONFIGURED(false, FixableBy.ADMIN),

    /**
     * 用脱敏列做了分组维度。
     *
     * <p>脱敏列渲染成 NULL 后再 GROUP BY，所有行会塌成一组，
     * 调用方能从「一共几组」推测出总行数量级。这是行级信息的泄露。
     */
    MASKED_DIMENSION(false, FixableBy.ADMIN),

    /**
     * 用脱敏列做了筛选条件。
     *
     * <p><b>与 {@link #MASKED_DIMENSION} 同属一类泄露，但更隐蔽。</b>
     * 维度泄露的是「一共几组」；筛选泄露的是「这一列的值是什么」——
     * 调用方不需要看到列，只要反复用不同的值筛选、看返回行数，
     * 就能二分查找出手机号、身份证号这类高熵字段。
     *
     * <p>同样是**策略配置问题**：如果一列不该被看到，它也不该被拿来提问。
     * 拒绝比放行可见、可修复（ADR-0007）。
     */
    MASKED_FILTER(false, FixableBy.ADMIN),

    /**
     * 窗口函数的排序/分区列没有出现在 GROUP BY 里。
     *
     * <p>{@code SUM(SUM(amount)) OVER (ORDER BY d)} 这类指标作用在聚合之上，
     * 它的排序依据 {@code d} 必须被分组 —— 否则生成的是
     * {@code SELECT ... OVER (ORDER BY d) FROM t}（没有 GROUP BY），
     * 引用未聚合列，数据库直接拒绝。
     *
     * <p>这是**可以自我修复**的：把那个列加进 groupBy 就行。所以
     * {@code recoverable = true}，建议里会直接说出加哪个列。
     */
    MISSING_WINDOW_GROUP_BY(true, FixableBy.AGENT),

    /**
     * 策略对查询要读的表判定为「一行都看不到」。
     *
     * <p>{@link com.liusongbo.cairn.spec.auth.RowScope.Denied} 是**默认值**，
     * 也是策略明确表达「这个主体在这张表上没有可见行」的方式。
     * 它必须变成拒绝，不能变成「不过滤」—— 后者把「一行都看不到」
     * 编译成了「全部可见」，方向恰好相反。
     */
    ROW_SCOPE_DENIED(false, FixableBy.ADMIN),

    /**
     * 用了层级筛选（{@code IN_SUBTREE} / {@code IN_ANCESTORS}），但模型里
     * 没有对应概念的父子关系声明。
     *
     * <p>没有声明就展开不了 —— 而**不能退化成「只匹配这个值」**：用户说的是
     * 「技术体系下面所有部门」，只筛那一个值会得到一个小的、看起来正常的数字。
     * 所以这里拒绝，并指出要在哪条关系上补什么。
     *
     * <p>修复人是模型作者：用户改不了模型。
     */
    HIERARCHY_UNBOUND(false, FixableBy.MODEL_AUTHOR),

    /**
     * 层级关系的标识列不是节点主键。
     *
     * <p>递归展开拿「标识列」当节点身份。那一列不唯一时，两个不同的节点
     * 在树里被并成一个 —— 展开出来的是**另一棵树**，而 SQL 合法、
     * 数字看着正常。这是本类拒绝里唯一一种「不拒绝就会静默错数」的。
     */
    HIERARCHY_ANCHOR(false, FixableBy.MODEL_AUTHOR),

    /**
     * 当前方言不支持递归 CTE。
     *
     * <p>不是查询写错了，也不是模型配错了 —— 是这个库做不到。所以
     * {@code recoverable=false}，{@code fixableBy=ADMIN}：要么换库，
     * 要么把层级预先展开成一张表。措辞里必须说清这一点，
     * 否则用户会一直改查询。
     */
    RECURSION_UNSUPPORTED(false, FixableBy.ADMIN),

    /**
     * 排序字段不是本次查询选出的列。
     *
     * <p>ORDER BY 只允许按已经选出的结果列排序（指标名或 groupBy 里的维度引用）。
     * 排序一个没被选出来的列，在不同库里表现不一 —— 有的允许、有的报错、
     * 有的按另一套规则解释。只允许已选出的列，语义明确且各库一致。
     *
     * <p>这是**调用方自己能改**的：把字段加进 metrics/groupBy，或改成已有的一项。
     */
    INVALID_ORDER_BY(true, FixableBy.AGENT),

    /**
     * 时间范围用错了字段或取值。
     *
     * <p>时间范围（{@code [from, to)}）只能作用在模型里声明为时间维度的字段上；
     * 对字符串、数字列做时间比较，在不同库上会各自做隐式转换或报错，
     * 结果不可预期。取值格式与先后顺序也在构造 {@code TimeRange} 时校验。
     *
     * <p>这是**调用方自己能改**的：换一个时间字段、改格式或调整起止。
     */
    INVALID_TIME_RANGE(true, FixableBy.AGENT),

    /**
     * 查询本身在语义上无意义 —— 例如没有任何指标。
     *
     * <p>{@code false} 表示「这不是一个可修复的拒绝」，而是调用方的 bug。
     */
    INVALID_QUERY(false, FixableBy.AGENT);

    private final boolean recoverable;
    private final FixableBy fixableBy;

    RejectionReason(boolean recoverable, FixableBy fixableBy) {
        this.recoverable = recoverable;
        this.fixableBy = fixableBy;
    }

    /**
     * 谁来修这个拒绝。
     *
     * <h2>为什么要区分</h2>
     *
     * <p>agent 拿到 {@code MISSING_CARDINALITY} 会反复重试 —— 它以为换个问法就行，
     * 而实际上要有人去模型里补基数。同样，{@code FORBIDDEN} 它怎么试都没用。
     *
     * <p>把它分类之后，agent 能立刻知道：<b>我可以自己改</b>、<b>要叫人改模型</b>、
     * <b>要叫人给权限</b>。省掉的是反复撞同一堵墙。
     *
     * <h2>与 {@link #isRecoverable()} 的分工</h2>
     *
     * <p>两个字段回答的是不同的问题：
     * <ul>
     *   <li>{@code recoverable} —— <b>这个请求本身能不能改好</b></li>
     *   <li>{@code fixableBy} —— <b>改的人是谁</b></li>
     * </ul>
     *
     * <p>{@link #INVALID_QUERY} 是两者分开的典型：它 {@code recoverable=false}
     * （不是正常会发生的拒绝，是调用方 bug），但 {@code fixableBy=AGENT}
     * —— 修的人是写查询的那个，不是管理员。
     */
    public FixableBy fixableBy() {
        return fixableBy;
    }

    /**
     * 谁能修复这个拒绝。
     */
    public enum FixableBy {
        /**
         * 调用方自己能改：换个名字、加个分组列、分开查。
         *
         * <p>agent 看到这个应当<b>直接重试</b>，用诊断里的建议。
         */
        AGENT,

        /**
         * 要改模型：补基数、配关系。
         *
         * <p>agent 重试没有意义 —— 模型不变，结论就不变。
         * 它应当停下来告诉人「这是配置问题，在哪改」。
         */
        MODEL_AUTHOR,

        /**
         * 要权限：申请、改策略。
         *
         * <p>agent 同样不能自己解决，而且**不该反复试探** ——
         * 那是越权尝试。
         */
        ADMIN
    }

    /**
     * 用户能否通过改变查询或模型配置绕过这个拒绝。
     *
     * <p>{@code false} 的原因应当被视为调用方错误，而不是用户体验问题。
     * 区分这个是为了让客户端决定：是展示「请换个问法」，还是报一个内部错误。
     */
    public boolean isRecoverable() {
        return recoverable;
    }

    /**
     * 面向用户的一句话说明。具体细节由编译器补充。
     *
     * <p>刻意写成陈述句而不是祈使句 —— 用户需要先理解原因，才知道要改什么。
     */
    public String explain() {
        return switch (this) {
            case UNKNOWN_REFERENCE -> "查询引用了模型里不存在的指标或字段";
            case AMBIGUOUS_FIELD -> "同一个名字在多个地方有定义，无法确定指哪一个";
            case UNSAFE_FANOUT -> "这个组合需要把会放大行数的表连起来，聚合结果会重复计算";
            case CHASM_TRAP -> "这两组指标来自不同的事实表，无法在行级安全地合并";
            case NON_ADDITIVE_MEASURE -> "这个指标不能跨粒度合并";
            case CONSTRAINT_VIOLATED -> "查询条件与模型声明的约束冲突";
            case MISSING_CARDINALITY -> "模型里缺少关系基数声明，无法证明聚合正确";
            case UNREACHABLE -> "这几张表之间没有可用的关联路径";
            case FORBIDDEN -> "无权访问请求的资源";
            case POLICY_MISCONFIGURED -> "权限策略要求的过滤字段在模型里不存在";
            case MASKED_DIMENSION -> "不能用脱敏列做分组维度";
            case MASKED_FILTER -> "不能用脱敏列做筛选条件";
            case ROW_SCOPE_DENIED -> "策略判定这个主体在这些表上没有可见的数据";
            case MISSING_WINDOW_GROUP_BY -> "这个指标是窗口函数，它的排序依据必须出现在分组里";
            case HIERARCHY_UNBOUND -> "模型里没有声明这个概念上的父子关系，层级筛选展开不了";
            case HIERARCHY_ANCHOR -> "层级关系用一列不唯一的字段当节点身份，展开出来的不是你以为的那棵树";
            case RECURSION_UNSUPPORTED -> "当前数据库不支持递归查询，层级筛选无法执行";
            case INVALID_ORDER_BY -> "排序字段不是本次查询选出的指标或分组维度";
            case INVALID_TIME_RANGE -> "时间范围只能作用在模型里的时间字段上";
            case INVALID_QUERY -> "查询本身不成立";
        };
    }

    /** 给调用方的修复建议模板，具体信息由编译器填入。 */
    public String suggestionTemplate() {
        return switch (this) {
            case UNKNOWN_REFERENCE -> "检查名字拼写，或用 list_metrics 查看可用指标";
            case AMBIGUOUS_FIELD -> "用「dataset.field」全名指定";
            case UNSAFE_FANOUT -> "分开查询，或为这些表配置安全的汇总粒度";
            case CHASM_TRAP -> "分开查询，或配置一个共享的汇总表";
            case NON_ADDITIVE_MEASURE -> "去掉与之并存的跨粒度指标，或在原生粒度上查询";
            case CONSTRAINT_VIOLATED -> "去掉与约束冲突的筛选条件";
            case MISSING_CARDINALITY -> "在模型的关系定义里补上基数";
            case UNREACHABLE -> "为这些表配置关联关系";
            case FORBIDDEN -> "联系管理员申请权限";
            case POLICY_MISCONFIGURED -> "联系管理员检查权限策略配置";
            case MASKED_DIMENSION -> "换一个维度；或联系管理员申请该列的完整访问权限";
            case MASKED_FILTER -> "不要用这一列筛选；换一列，或联系管理员申请该列的完整访问权限";
            case ROW_SCOPE_DENIED -> "联系管理员申请这张表的数据权限";
            case MISSING_WINDOW_GROUP_BY -> "把提示里指出的那个字段加到 groupBy 里";
            case HIERARCHY_UNBOUND -> "在模型的关系上加层级声明；或改用普通的 IN 精确列出要包含的值";
            case HIERARCHY_ANCHOR -> "在模型里把这条层级关系的 to_columns 改成该表的主键列";
            case RECURSION_UNSUPPORTED -> "换一个支持递归 CTE 的数据库，或联系管理员把层级预先展开成一张表";
            case INVALID_ORDER_BY -> "排序字段只能是本次查询的指标名或 groupBy 里的维度引用：把它加进 metrics/groupBy，或改成已有的一项";
            case INVALID_TIME_RANGE -> "用模型里标记为时间维度的字段名，日期写成 YYYY-MM-DD 或 YYYY-MM-DDTHH:mm[:ss]，且 from 早于 to";
            case INVALID_QUERY -> "这是调用方错误：查询结构不完整";
        };
    }

    /** 一次编译可能同时命中多个原因。 */
    public static List<RejectionReason> all() {
        return List.of(values());
    }
}
