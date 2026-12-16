package com.liusongbo.cairn.web.dto;

import java.util.List;
import java.util.Map;

/**
 * 审计查询的聚合统计。
 *
 * @param byOutcome       按结论分布
 * @param topReasons      最常见的拒绝原因
 * @param topUsers        最活跃的用户
 * @param topMetrics      最常被查的指标
 * @param topDeniedShapes 被拒次数最多的「用户 · 指标 · 原因」组合
 */
public record AuditStatsView(
        Map<String, Integer> byOutcome,
        List<AuditCountView> topReasons,
        List<AuditCountView> topUsers,
        List<AuditCountView> topMetrics,
        List<AuditCountView> topDeniedShapes) {
}
