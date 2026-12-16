package com.liusongbo.cairn.web.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;

/** 指标治理元数据（表 {@code cairn_metric_owner}）：责任人、SLA、复核周期。 */
@Data
@TableName("cairn_metric_owner")
public class CairnMetricOwner {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String modelName;

    private String metricName;

    private String owner;

    private String backup;

    private String sla;

    private Integer reviewDays;

    private String description;

    private Integer rev;

    private String updatedBy;

    private Instant updatedAt;

    /** 复核到期了没有。周期为空或 0 视为不复核。 */
    public boolean reviewOverdue(Instant now) {
        if (reviewDays == null || reviewDays <= 0 || updatedAt == null) {
            return false;
        }
        return updatedAt.plusSeconds(reviewDays * 86400L).isBefore(now);
    }
}
