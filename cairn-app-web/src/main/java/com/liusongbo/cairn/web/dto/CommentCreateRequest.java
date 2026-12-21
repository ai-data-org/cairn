package com.liusongbo.cairn.web.dto;

/** {@code POST /api/v1/comments} 的请求体。 */
public record CommentCreateRequest(String subject, String body, String author) {
}
