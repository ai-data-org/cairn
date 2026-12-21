package com.liusongbo.cairn.web.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

/** {@code POST /api/v1/try} 的请求体。query 原样转发给查询服务。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record TryRequest(
        String user,
        List<String> roles,
        Map<String, Object> attrs,
        JsonNode query) {
}
