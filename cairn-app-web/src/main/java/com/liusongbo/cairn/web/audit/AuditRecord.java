package com.liusongbo.cairn.web.audit;

import com.liusongbo.cairn.spec.ir.Filter;
import com.liusongbo.cairn.spec.ir.MetricQuery;
import com.liusongbo.cairn.spec.ir.TimeGrain;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * 一条审计记录：谁、问了什么、结果怎样。
 *
 * <h2>不记录返回的数据</h2>
 *
 * <p>见 ADR-0009：审计库存了返回数据，它就成了「所有查询结果的合集」——
 * 攻击者拿到审计库读权限就等于拿到全公司数据，而审计库的访问控制
 * 通常比业务库宽松。
 *
 * <p>「他看到了什么」可以从「他查了什么 + 权限策略 + 行数」重建，
 * 需要具体值时按 trace id 重放。
 *
 * @param traceId   请求标识。重放时用它定位
 * @param at        发生时间
 * @param userId    主体
 * @param roles     角色
 * @param outcome   结论
 * @param reason    拒绝原因（仅 rejected 时有值）
 * @param query     查询意图
 * @param sql       编译产出的 SQL（仅 compiled/executed 时有值）
 * @param params    绑定参数（**已脱敏**）
 * @param rowCount  返回行数（仅 executed 时有值）
 * @param truncated 是否被截断
 * @param elapsedMs 耗时
 * @param error     内部错误摘要（仅 failed 时有值，**不含堆栈**）
 */
public record AuditRecord(
        String traceId,
        Instant at,
        String userId,
        Set<String> roles,
        Outcome outcome,
        String reason,
        QueryIntent query,
        String sql,
        List<Object> params,
        Integer rowCount,
        boolean truncated,
        long elapsedMs,
        String error
) {

    public AuditRecord {
        if (traceId == null || traceId.isBlank()) {
            throw new IllegalArgumentException("traceId 不能为空");
        }
        at = at == null ? Instant.now() : at;
        roles = roles == null ? Set.of() : Set.copyOf(roles);
        params = params == null ? List.of() : List.copyOf(params);
    }

    /** 结论。四种，覆盖「编译阶段」与「执行阶段」的全部出口。 */
    public enum Outcome {
        /** 编译成功，未执行（{@code /compile}）。 */
        COMPILED,
        /** 拒绝。原因见 {@link #reason()}。 */
        REJECTED,
        /** 执行成功。 */
        EXECUTED,
        /** 编译或执行时出了内部错误。 */
        FAILED
    }

    /** 查询意图：调用方要什么。与 {@link MetricQuery} 等价，但故意独立 —— 它是审计格式。 */
    public record QueryIntent(
            List<String> metrics,
            List<String> groupBy,
            List<String> filterFields,
            String grain
    ) {
        public QueryIntent {
            metrics = metrics == null ? List.of() : List.copyOf(metrics);
            groupBy = groupBy == null ? List.of() : List.copyOf(groupBy);
            filterFields = filterFields == null ? List.of() : List.copyOf(filterFields);
        }

        public static QueryIntent of(MetricQuery q) {
            return new QueryIntent(
                    q.metrics(),
                    q.groupBy(),
                    q.filters().stream().map(Filter::field).toList(),
                    q.grain().name());
        }
    }
}
