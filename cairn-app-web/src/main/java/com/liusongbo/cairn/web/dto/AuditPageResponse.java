package com.liusongbo.cairn.web.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * {@code GET /api/v1/audit} 的响应体。
 *
 * <p>{@code available=false} 时只带 {@code reason}，不带分页与列表字段
 * （用 {@code @JsonInclude(NON_NULL)} 省略）—— 前端据此区分
 * 「查不了」与「没有记录」。
 *
 * @param available 审计库是否可查
 * @param reason    不可查时的原因
 * @param days      查询时间窗（天）
 * @param page      当前页
 * @param size      每页条数
 * @param total     命中总数
 * @param entries   当页记录
 * @param stats     聚合统计
 */
public record AuditPageResponse(
        boolean available,
        @JsonInclude(JsonInclude.Include.NON_NULL) String reason,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer days,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer page,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer size,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer total,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<AuditEntryView> entries,
        @JsonInclude(JsonInclude.Include.NON_NULL) AuditStatsView stats) {

    public static AuditPageResponse unavailable(String reason) {
        return new AuditPageResponse(false, reason, null, null, null, null, null, null);
    }
}
