package com.liusongbo.cairn.web.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * 审计列表中的一条记录。
 *
 * <p>可缺省字段用 {@code @JsonInclude(NON_NULL)}：没有值的键不出现，
 * 与旧的手工 Map 响应保持一致。**不包含 {@code params} 的原始值**。
 *
 * @param traceId      请求标识
 * @param at           发生时间（ISO-8601）
 * @param userId       主体
 * @param roles        角色
 * @param outcome      结论
 * @param reason       拒绝原因
 * @param metrics      查询的指标
 * @param groupBy      查询的维度
 * @param filterFields 筛选字段名
 * @param grain        时间粒度
 * @param rowCount     返回行数
 * @param truncated    是否被截断
 * @param elapsedMs    耗时（毫秒）
 * @param errorMsg     内部错误摘要
 * @param sql          编译产出的 SQL
 */
public record AuditEntryView(
        String traceId,
        @JsonInclude(JsonInclude.Include.NON_NULL) String at,
        String userId,
        List<String> roles,
        String outcome,
        @JsonInclude(JsonInclude.Include.NON_NULL) String reason,
        List<String> metrics,
        List<String> groupBy,
        List<String> filterFields,
        @JsonInclude(JsonInclude.Include.NON_NULL) String grain,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer rowCount,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean truncated,
        @JsonInclude(JsonInclude.Include.NON_NULL) Long elapsedMs,
        @JsonInclude(JsonInclude.Include.NON_NULL) String errorMsg,
        @JsonInclude(JsonInclude.Include.NON_NULL) String sql) {
}
