package com.liusongbo.cairn.web.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * {@code DELETE /api/v1/models/{name}} 的响应体。
 *
 * @param status       固定为 {@code "deleted"}
 * @param name         模型名
 * @param wasPublished 是否曾被发布 —— 为 true 时 {@code /query} 会开始返回 409
 * @param note         显著提示；仅曾被发布时出现
 */
public record DeleteModelResponse(
        String status,
        String name,
        boolean wasPublished,
        @JsonInclude(JsonInclude.Include.NON_NULL) String note) {
}
