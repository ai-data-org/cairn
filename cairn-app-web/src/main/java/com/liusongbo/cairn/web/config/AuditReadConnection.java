package com.liusongbo.cairn.web.config;

import java.sql.Connection;

/** 影响面分析 / 审计查询用的只读审计库连接（可为 null：未配置审计库）。 */
public record AuditReadConnection(Connection connection) {
}
