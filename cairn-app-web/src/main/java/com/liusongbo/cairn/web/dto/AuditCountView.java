package com.liusongbo.cairn.web.dto;

/**
 * 审计统计里的「键 → 次数」条目。
 *
 * @param key   统计维度取值（拒绝原因、用户、指标或被拒形状）
 * @param count 出现次数
 */
public record AuditCountView(String key, int count) {
}
