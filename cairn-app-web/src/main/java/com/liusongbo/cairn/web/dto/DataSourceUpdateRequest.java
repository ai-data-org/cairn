package com.liusongbo.cairn.web.dto;

/**
 * {@code PUT /api/v1/datasources/{name}} 的请求体。
 *
 * <p>{@code password}：null = 保持原密码；空串 = 清除密码；非空 = 设置新密码。
 * 池参数为 null 表示保持原值。
 */
public record DataSourceUpdateRequest(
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
        Integer rev,
        String by) {
}
