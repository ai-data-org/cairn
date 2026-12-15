package com.liusongbo.cairn.web.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/**
 * {@code POST /api/v1/versions/{id}/structure} 的请求体。
 *
 * <p>未知字段忽略 —— 前端会把 GET structure 返回的整个对象回传，
 * 其中包含只读的 metrics。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ModelStructureRequest(
        Integer rev,
        String name,
        String description,
        List<DatasetDraft> datasets,
        List<RelationshipDraft> relationships) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DatasetDraft(
            String name,
            String source,
            List<String> primaryKey,
            String description,
            List<FieldDraft> fields) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FieldDraft(
            String name,
            String sql,
            String datatype,
            Boolean isTime,
            String description,
            String concept) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RelationshipDraft(
            String name,
            String from,
            String to,
            List<String> fromColumns,
            List<String> toColumns,
            String cardinality,
            String hierarchy,
            String closureTable) {
    }
}
