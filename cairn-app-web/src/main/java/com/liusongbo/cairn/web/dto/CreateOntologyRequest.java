package com.liusongbo.cairn.web.dto;

/** {@code POST /api/v1/ontologies} 的请求体。 */
public record CreateOntologyRequest(String name, String description, String by) {
}
