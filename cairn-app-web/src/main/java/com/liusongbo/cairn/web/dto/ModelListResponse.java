package com.liusongbo.cairn.web.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * {@code GET /api/v1/models} 的响应体。
 *
 * <p>不带 {@code page}/{@code size} 时返回全部（老前端兼容）；带了之后
 * {@code total} 是筛选后的总数，{@code totalAll} 是全量。
 *
 * @param models   当页模型
 * @param total    筛选后的总数
 * @param totalAll 全量模型数
 * @param page     页码（仅分页时出现）
 * @param size     每页条数（仅分页时出现）
 * @param totals   全量总览统计
 */
public record ModelListResponse(
        List<ModelSummaryView> models,
        int total,
        int totalAll,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer page,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer size,
        ModelTotals totals) {
}
