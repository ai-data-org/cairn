package com.liusongbo.cairn.web.dto;

/**
 * 一条悬空引用：已发布模型的某个字段挂在本体中**不存在**的概念上。
 *
 * <p>正常应当是空；非空说明有模型发布时本体里还有这个概念，之后被删了。
 * 给出逐字段明细而不是数量 —— 只知道「有 2 个坏了」没法修，
 * 得知道是哪两个、挂的是哪个概念。
 *
 * @param model   模型名
 * @param dataset 数据集名
 * @param field   字段名
 * @param concept 指向的不存在概念名
 */
public record DanglingRef(String model, String dataset, String field, String concept) {
}
