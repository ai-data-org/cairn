package com.liusongbo.cairn.web.dto;

/**
 * {@code POST /api/v1/models} 的响应体。
 *
 * <p>新建模型会同时建一个空草稿，所以响应里直接给出 {@code draftId} ——
 * 详情页才能打开它。
 *
 * @param id      模型 id
 * @param name    模型名
 * @param draftId 自动建出的第一个草稿 id
 */
public record CreateModelResponse(long id, String name, long draftId) {
}
