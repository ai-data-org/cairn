package com.liusongbo.cairn.web.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/** {@code POST /api/v1/policy/rules/reorder} 的请求体：按给出的 id 顺序重排全部规则。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PolicyReorderRequest(List<Long> ids, Integer rev, String by) {
}
