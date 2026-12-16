package com.liusongbo.cairn.web.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;

/** 权限策略（表 {@code cairn_access_policy}），单行表，id 固定为 1。 */
@Data
@TableName("cairn_access_policy")
public class CairnAccessPolicy {

    @TableId(type = IdType.INPUT)
    private Integer id;

    private String doc;

    private Integer rev;

    private String updatedBy;

    private Instant updatedAt;
}
