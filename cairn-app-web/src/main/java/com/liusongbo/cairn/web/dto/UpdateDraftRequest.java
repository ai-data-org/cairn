package com.liusongbo.cairn.web.dto;

/** {@code PUT /api/v1/versions/{id}} 的请求体。 */
public record UpdateDraftRequest(String doc, Integer rev, String by) {
}
