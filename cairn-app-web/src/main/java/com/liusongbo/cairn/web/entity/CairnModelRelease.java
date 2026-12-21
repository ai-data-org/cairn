package com.liusongbo.cairn.web.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;

/** 发布记录（表 {@code cairn_model_release}）：谁在什么时候发布了什么版本。 */
@Data
@TableName("cairn_model_release")
public class CairnModelRelease {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long modelId;

    private Long versionId;

    private String releasedBy;

    private Instant releasedAt;

    private String note;
}
