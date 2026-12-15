package com.liusongbo.cairn.web.dto;

import java.util.List;

/**
 * {@code GET /api/v1/models/{name}/versions} 的响应体。
 *
 * @param modelId   模型 id
 * @param modelName 模型名
 * @param versions  版本列表（新到旧）
 */
public record VersionListResponse(long modelId, String modelName, List<VersionSummary> versions) {
}
