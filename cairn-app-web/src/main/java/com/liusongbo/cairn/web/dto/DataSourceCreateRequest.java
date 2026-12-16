package com.liusongbo.cairn.web.dto;

/** {@code POST /api/v1/datasources} 的请求体。 */
public record DataSourceCreateRequest(
        String name,
        String jdbcUrl,
        String dialect,
        String username,
        String description,
        String password,
        Integer poolMaxSize,
        Integer poolMinIdle,
        Long poolConnectionTimeoutMs,
        Long poolIdleTimeoutMs,
        Long poolMaxLifetimeMs,
        String by) {
}
