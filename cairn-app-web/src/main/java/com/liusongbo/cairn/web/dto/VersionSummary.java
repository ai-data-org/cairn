package com.liusongbo.cairn.web.dto;

/**
 * 版本列表中的一项（不含 {@code doc} —— 列表可能很长，内容单独取）。
 *
 * @param id        版本 id
 * @param versionNo 版本号
 * @param status    DRAFT / PUBLISHED / ARCHIVED
 * @param rev       乐观锁版本号
 * @param createdBy 创建人
 * @param updatedBy 最后编辑人
 */
public record VersionSummary(
        long id,
        int versionNo,
        String status,
        int rev,
        String createdBy,
        String updatedBy) {
}
