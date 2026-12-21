package com.liusongbo.cairn.web.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;

/** 模型健康度快照（表 {@code cairn_health_snapshot}）。 */
@Data
@TableName("cairn_health_snapshot")
public class CairnHealthSnapshot {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Instant takenAt;

    private String modelName;

    private Integer score;

    private Integer blocking;

    private Integer quality;

    /** 未通过的检查项 id，逗号分隔；空表示全过。 */
    private String failingIds;
}
