package com.liusongbo.cairn.web.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 模型列表中的一项。
 *
 * <p>可缺省的字段（发布版本号、最后发布时间、最后编辑人）用
 * {@code @JsonInclude(NON_NULL)} —— 与老响应的「没有就不出现该键」一致。
 *
 * @param id                 模型 id
 * @param name               模型名
 * @param description        说明，可能为 null
 * @param published          是否有已发布版本（前端据此决定能不能点「查询」）
 * @param publishedVersion   已发布版本的版本号
 * @param publishedVersionId 已发布版本的 id
 * @param versionCount       总版本数（含草稿与已归档）
 * @param draftCount         草稿数，大于 0 表示有未发布出去的改动
 * @param lastPublishedAt    最后一次发布时间（ISO-8601）
 * @param lastUpdatedBy      最后编辑人
 */
public record ModelSummaryView(
        long id,
        String name,
        String description,
        boolean published,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer publishedVersion,
        @JsonInclude(JsonInclude.Include.NON_NULL) Long publishedVersionId,
        long versionCount,
        long draftCount,
        @JsonInclude(JsonInclude.Include.NON_NULL) String lastPublishedAt,
        @JsonInclude(JsonInclude.Include.NON_NULL) String lastUpdatedBy) {
}
