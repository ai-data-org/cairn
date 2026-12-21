package com.liusongbo.cairn.web.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/** 权限策略规则（表 {@code cairn_policy_rule}）。position 越小越先匹配。 */
@Data
@TableName("cairn_policy_rule")
public class CairnPolicyRule {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Integer position;

    private String name;

    /** 角色列表 JSON 数组；空数组 = 所有人。 */
    private String rolesJson;

    private String metric;

    private String dataset;

    /** allow / deny。 */
    private String effect;

    /** 行级条件 JSON 数组。 */
    private String rowsJson;

    /** 脱敏列 JSON 数组。 */
    private String maskJson;
}
