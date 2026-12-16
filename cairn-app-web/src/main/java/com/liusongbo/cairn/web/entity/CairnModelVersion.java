package com.liusongbo.cairn.web.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;

/** 模型版本（表 {@code cairn_model_version}）。已发布的版本内容不可变。 */
@Data
@TableName("cairn_model_version")
public class CairnModelVersion {

    /** 版本状态。存库为枚举名（DRAFT / PUBLISHED / ARCHIVED）。 */
    public enum Status {
        /** 编辑中。不能被 /query 使用（ADR-0010）。 */
        DRAFT,
        /** 已发布。同一模型同时只有一个。 */
        PUBLISHED,
        /** 曾经发布过、后来被替换。保留供追溯。 */
        ARCHIVED
    }

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long modelId;

    private Integer versionNo;

    private Status status;

    private String doc;

    private Integer rev;

    private String createdBy;

    private Instant createdAt;

    private String updatedBy;

    private Instant updatedAt;

    private String publishedBy;

    private Instant publishedAt;
}
