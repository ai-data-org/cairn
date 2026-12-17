package com.liusongbo.cairn.web.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;
import java.util.Map;

/**
 * 单条策略规则的新建/修改请求（{@code POST /api/v1/policy/rules}、
 * {@code PUT /api/v1/policy/rules/{id}}）。
 *
 * <p>{@code rev} 是读到的策略版本号，不匹配返回 409。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PolicyRuleSaveRequest(
        String name,
        List<String> roles,
        String metric,
        String dataset,
        String effect,
        List<RowDraft> rows,
        List<String> mask,
        Integer rev,
        String by) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RowDraft(String field, String operator, String value) {
    }
}
