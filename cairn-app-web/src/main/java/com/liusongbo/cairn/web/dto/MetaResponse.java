package com.liusongbo.cairn.web.dto;

/**
 * 服务端自身信息。
 *
 * <p>前端的预览/编译需要一个默认方言。之前前端写死 postgresql ——
 * 数据源其实是 MySQL 时，预览出来的 SQL 用双引号，贴到库里语法错。
 * 让前端问服务端要，只有一处真相。
 *
 * @param dialect 默认 SQL 方言名（{@code mysql} / {@code postgresql} / …）
 * @param iamEnabled 是否启用了 IAM 认证（前端据此显示登录态）
 */
public record MetaResponse(String dialect, boolean iamEnabled) {
}
