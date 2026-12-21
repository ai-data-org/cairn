package com.liusongbo.cairn.spec.plan;

import java.util.List;

/**
 * 规划结果：要么是一份 {@link Plan}，要么是拒绝理由。
 *
 * <p>形状与 {@link CompileResult} 平行，但层次不同：
 * {@code CompileResult} 是给使用者的（含 SQL），这个是内部的（只有计划）。
 * 分开的理由是规划器要能单独测试，不必构造 SQL 渲染器。
 */
public sealed interface PlanningResult permits PlanningResult.Planned, PlanningResult.Failure {

    /**
     * 规划成功。
     *
     * @param warnings 不阻止规划、但用户应当知道的（例如粒度被自动提升、
     *                 分治聚合中某段路径会放大但数字不受影响）
     */
    record Planned(Plan plan, List<CompileResult.Diagnostic> warnings) implements PlanningResult {
        public Planned {
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }
    }

    /** 拒绝。 */
    record Failure(
            List<CompileResult.Diagnostic> diagnostics,
            List<CompileResult.Alternative> alternatives
    ) implements PlanningResult {
        public Failure {
            if (diagnostics == null || diagnostics.isEmpty()) {
                throw new IllegalArgumentException("拒绝必须带原因");
            }
            diagnostics = List.copyOf(diagnostics);
            alternatives = alternatives == null ? List.of() : List.copyOf(alternatives);
        }
    }

    static PlanningResult planned(Plan plan) {
        return new Planned(plan, List.of());
    }

    static PlanningResult planned(Plan plan, List<CompileResult.Diagnostic> warnings) {
        return new Planned(plan, warnings);
    }

    static PlanningResult failed(List<CompileResult.Diagnostic> diagnostics,
                                 List<CompileResult.Alternative> alternatives) {
        return new Failure(diagnostics, alternatives);
    }
}
