package com.liusongbo.cairn.web.dto;

/**
 * 模型列表顶部的总览统计。**全量**（筛选前）的数字 —— 筛选后的统计没有意义。
 *
 * @param published   已发布模型数
 * @param unpublished 未发布模型数
 * @param pending     有草稿的模型数
 */
public record ModelTotals(int published, int unpublished, int pending) {
}
