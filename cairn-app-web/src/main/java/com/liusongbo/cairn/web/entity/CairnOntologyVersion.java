package com.liusongbo.cairn.web.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.liusongbo.cairn.web.entity.CairnModelVersion.Status;
import lombok.Data;

import java.time.Instant;

/** 本体版本（表 {@code cairn_ontology_version}）。状态机与模型版本一致。 */
@Data
@TableName("cairn_ontology_version")
public class CairnOntologyVersion {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long ontologyId;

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
