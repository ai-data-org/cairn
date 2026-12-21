package com.liusongbo.cairn.web.dto;

import java.util.List;

/** {@code POST /api/v1/versions/{id}/concepts} 的请求体。 */
public record EditConceptsRequest(List<Change> changes) {

    public record Change(String dataset, String field, String concept) {
    }
}
