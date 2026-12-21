package com.liusongbo.cairn.web.dto;

/**
 * {@code POST /api/v1/models/{name}/versions} 的请求体。
 *
 * <p>不加 {@code @Valid}：老 handler 先查模型是否存在（不存在 → 404）再读 body，
 * 这个顺序是契约测试记录下来的基线。校验放在 service 里，按同样顺序做。
 *
 * @param doc 模型文档（YAML）
 * @param by  操作人，缺省 {@code anonymous}
 */
public record CreateDraftRequest(String doc, String by) {
}
