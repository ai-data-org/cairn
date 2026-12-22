package com.liusongbo.cairn.spec.plan;

import com.liusongbo.cairn.spec.ir.OrderBy;
import com.liusongbo.cairn.spec.ir.TimeRange;

import java.util.List;

/**
 * 一次编译的结果：要么是一段可执行的 SQL，要么是一个原因清楚的拒绝。
 *
 * <h2>为什么用 sealed 而不是 Optional / 抛异常</h2>
 *
 * <ul>
 *   <li>{@code Optional} 丢掉了「为什么拒绝」—— 而拒绝原因正是这个项目的产品</li>
 *   <li>异常让「拒绝」看起来像故障，而它是**正常结果**（见 ADR-0001）</li>
 *   <li>sealed 让调用方在编译期被迫处理两种情况，不会漏掉 Rejected 分支</li>
 * </ul>
 */
public sealed interface CompileResult permits CompileResult.Compiled, CompileResult.Rejected {

    /**
     * 成功。SQL 与它的生成依据一起返回 —— 计划本身要能被审计。
     *
     * <p>{@code params} 是 SQL 里 {@code ?} 的绑定值，按出现顺序。
     * <b>必须带出来</b>：筛选值是参数化的（防注入），
     * 调用方只拿到 SQL 而不知道参数，就无法执行。
     */
    record Compiled(
            String sql,
            List<Object> params,
            /**
             * 执行计划。**执行层需要它** —— 从它的 dataset 名才能确定连哪个数据源。
             * {@link #plan()} 是给审计看的摘要，丢了 dataset 的物理来源。
             */
            Plan executionPlan,
            QueryPlan plan,
            List<Diagnostic> notes,
            /**
             * 「这个数字为什么对」—— 逐条来自编译期真实执行的判定（ADR-0031）。
             *
             * <p>与 {@link #plan()} 的分工：plan 说「读了什么」，evidence 说「凭什么可信」。
             * 它可以为空（老构造器），但**能算出来时必须算** ——
             * 一个总是返回空证据的引擎，等于没有证据。
             */
            Evidence evidence
    ) implements CompileResult {
        public Compiled {
            if (sql == null || sql.isBlank()) {
                throw new IllegalArgumentException("编译成功却没有 SQL");
            }
            params = params == null ? List.of() : java.util.Collections.unmodifiableList(
                    new java.util.ArrayList<>(params));
            // 占位符个数必须与参数个数一致。不一致会让执行时抛一个
            // 「参数索引越界」，而那个错误不告诉你哪个筛选条件出了问题。
            long placeholders = sql.chars().filter(c -> c == '?').count();
            if (placeholders != params.size()) {
                throw new IllegalStateException(
                        "SQL 有 " + placeholders + " 个占位符，但有 " + params.size() + " 个参数");
            }
            notes = notes == null ? List.of() : List.copyOf(notes);
        }

        /** 本次查询的排序（来自计划摘要）。 */
        public List<OrderBy> orderBy() {
            return plan == null ? List.of() : plan.orderBy();
        }

        /** 本次查询的时间范围（来自计划摘要）。 */
        public TimeRange timeRange() {
            return plan == null ? null : plan.timeRange();
        }

        /** 兼容构造器：没有参数的场景（测试与短期迁移）。 */
        public Compiled(String sql, QueryPlan plan, List<Diagnostic> notes) {
            this(sql, List.of(), null, plan, notes, null);
        }

        /** 兼容构造器：有执行计划但没有证据（测试与短期迁移）。 */
        public Compiled(String sql, List<Object> params, Plan executionPlan,
                        QueryPlan plan, List<Diagnostic> notes) {
            this(sql, params, executionPlan, plan, notes, null);
        }
    }

    /**
     * 拒绝。
     *
     * <p>{@code suggestions} 是可执行的替代方案（例如「分开查这两个指标」），
     * 让调用方（尤其是 agent）能自我修复，而不是把问题抛回给用户。
     */
    record Rejected(
            List<Diagnostic> diagnostics,
            List<Alternative> alternatives
    ) implements CompileResult {
        public Rejected {
            if (diagnostics == null || diagnostics.isEmpty()) {
                // 一个没有原因的拒绝是不可调试的。这是编译器 bug，不是用户问题。
                throw new IllegalArgumentException("拒绝必须至少带一条诊断");
            }
            diagnostics = List.copyOf(diagnostics);
            alternatives = alternatives == null ? List.of() : List.copyOf(alternatives);
        }

        /** 主要拒绝原因 —— 用于客户端做分支判断。 */
        public RejectionReason primaryReason() {
            return diagnostics.get(0).reason();
        }
    }

    /**
     * 一条诊断：原因 + 具体信息 + 修复建议。
     */
    record Diagnostic(
            RejectionReason reason,
            Severity severity,
            String message,
            List<String> related
    ) {
        public Diagnostic {
            if (reason == null) {
                throw new IllegalArgumentException("诊断必须带原因");
            }
            severity = severity == null ? Severity.ERROR : severity;
            related = related == null ? List.of() : List.copyOf(related);
        }

        /** 只有原因与消息的最简形态。 */
        public static Diagnostic error(RejectionReason reason, String message) {
            return new Diagnostic(reason, Severity.ERROR, message, List.of());
        }

        public static Diagnostic warn(RejectionReason reason, String message) {
            return new Diagnostic(reason, Severity.WARNING, message, List.of());
        }

        public enum Severity {
            /** 阻止编译。 */
            ERROR,
            /** 不阻止编译，但用户应当知道。例如粒度被自动提升。 */
            WARNING,
            /** 纯信息，例如「已自动使用分治聚合」。 */
            INFO
        }
    }

    /**
     * 一个可行的替代方案。结构化而不是一句话，
     * 这样 agent 可以直接拿它构造下一次查询。
     */
    record Alternative(
            String description,
            List<String> metrics,
            List<String> groupBy
    ) {
        public Alternative {
            metrics = metrics == null ? List.of() : List.copyOf(metrics);
            groupBy = groupBy == null ? List.of() : List.copyOf(groupBy);
        }
    }
}
