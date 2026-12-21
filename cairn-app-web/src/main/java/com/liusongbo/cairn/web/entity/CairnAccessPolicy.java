package com.liusongbo.cairn.web.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;

/** 权限策略元数据（表 {@code cairn_access_policy}），单行表，id 固定为 1。 */
@Data
@TableName("cairn_access_policy")
public class CairnAccessPolicy {

    @TableId(type = IdType.INPUT)
    private Integer id;

    /** 最近一次导出/导入的 YAML 快照；运行时以 cairn_policy_rule 为准。 */
    private String doc;

    /** 没有规则命中时的默认判定：deny / allow。 */
    private String fallback;

    private Integer rev;

    private String updatedBy;

    private Instant updatedAt;
}
