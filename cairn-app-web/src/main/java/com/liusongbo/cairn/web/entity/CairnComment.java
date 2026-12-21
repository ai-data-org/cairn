package com.liusongbo.cairn.web.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;

/** 协作评论（表 {@code cairn_comment}）。追加式，没有更新与删除。 */
@Data
@TableName("cairn_comment")
public class CairnComment {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** model:<名> / metric:<模型>.<指标> / version:<id> */
    private String subject;

    private String body;

    private String author;

    private Instant createdAt;
}
