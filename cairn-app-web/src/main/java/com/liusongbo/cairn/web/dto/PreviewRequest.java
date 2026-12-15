package com.liusongbo.cairn.web.dto;

import java.util.List;

/** {@code POST /api/v1/versions/{id}/preview} 的请求体。 */
public record PreviewRequest(List<String> metrics, List<String> groupBy, String dialect) {
}
