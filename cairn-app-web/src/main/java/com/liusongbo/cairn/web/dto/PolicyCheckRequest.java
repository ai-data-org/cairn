package com.liusongbo.cairn.web.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;
import java.util.Map;

/** {@code POST /api/v1/policy/check} 的请求体。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PolicyCheckRequest(
        String user,
        List<String> roles,
        Map<String, String> attrs,
        String model,
        String metric,
        String dataset) {
}
