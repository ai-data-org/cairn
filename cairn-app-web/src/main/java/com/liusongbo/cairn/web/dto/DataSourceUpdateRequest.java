package com.liusongbo.cairn.web.dto;

/** {@code PUT /api/v1/datasources/{name}} 的请求体。 */
public record DataSourceUpdateRequest(
        String name,
        String jdbcUrl,
        String dialect,
        String username,
        String description,
        Integer rev,
        String by) {
}
