package com.liusongbo.cairn.web.dto;

/** {@code PUT /api/v1/owners} 的请求体。 */
public record OwnerSaveRequest(
        String model,
        String metric,
        String owner,
        String backup,
        String sla,
        Integer reviewDays,
        String description,
        Integer rev,
        String by) {
}
