package com.liusongbo.cairn.web.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.Instant;

/** 查询审计（表 {@code cairn_audit}）。不记录返回数据，参数已脱敏。 */
@Data
@TableName("cairn_audit")
public class CairnAudit {

    @TableId(value = "trace_id", type = IdType.INPUT)
    private String traceId;

    private Instant atTime;

    private String userId;

    private String roles;

    private String outcome;

    private String reason;

    private String metrics;

    private String groupBy;

    private String filterFields;

    private String grain;

    private String sqlText;

    private String params;

    private Integer rowCount;

    private Boolean truncated;

    private Long elapsedMs;

    private String errorMsg;
}
