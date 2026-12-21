package com.liusongbo.cairn.web.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.liusongbo.cairn.web.entity.CairnPolicyRule;
import org.apache.ibatis.annotations.Mapper;

/** 权限策略规则表（cairn_policy_rule）Mapper。 */
@Mapper
public interface CairnPolicyRuleMapper extends BaseMapper<CairnPolicyRule> {
}
