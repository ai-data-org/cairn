package com.liusongbo.cairn.web.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * {@code POST /api/v1/models} 的请求体。
 *
 * <p>校验消息保持老 handler 的「缺少字段：…」措辞 —— 前端会把它直接显示给用户。
 *
 * @param name        模型名（进 URL，限 ASCII，由 {@code CairnModelRepository} 再校验格式）
 * @param description 说明
 * @param by          操作人，缺省 {@code anonymous}
 */
public record CreateModelRequest(
        @NotBlank(message = "缺少字段：name") String name,
        @NotBlank(message = "缺少字段：description") String description,
        String by) {
}
