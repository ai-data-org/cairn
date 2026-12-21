package com.liusongbo.cairn.web.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;

/** 本体容器（表 {@code cairn_ontology}）。内容在版本表里。 */
@Data
@TableName("cairn_ontology")
public class CairnOntology {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String name;

    private String description;

    private Instant createdAt;

    /** 非空表示已软删除。 */
    private Instant deletedAt;
}
