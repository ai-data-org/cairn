package com.liusongbo.cairn.web.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;

/** 语义模型容器（表 {@code cairn_model}）。内容在版本表里。 */
@Data
@TableName("cairn_model")
public class CairnModel {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String name;

    private String description;

    private Instant createdAt;

    /** 非空表示已软删除，不再出现在列表与查询中。 */
    private Instant deletedAt;
}
