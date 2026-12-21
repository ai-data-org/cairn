package com.liusongbo.cairn.web.dto;

/** {@code PUT /api/v1/policy} 的请求体。 */
public record SavePolicyRequest(String doc, Integer rev, String by) {
}
