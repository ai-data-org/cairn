package com.liusongbo.cairn.web.dto;

/**
 * 一个模型版本的完整内容。
 *
 * @param id        版本 id
 * @param modelId   所属模型 id
 * @param versionNo 版本号
 * @param status    DRAFT / PUBLISHED / ARCHIVED
 * @param rev       乐观锁版本号
 * @param createdBy 创建人
 * @param updatedBy 最后编辑人
 * @param doc       模型文档（YAML）
 */
public record ModelVersionView(
        long id,
        long modelId,
        int versionNo,
        String status,
        int rev,
        String createdBy,
        String updatedBy,
        String doc) {
}
