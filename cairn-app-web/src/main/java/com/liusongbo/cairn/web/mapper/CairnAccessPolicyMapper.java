package com.liusongbo.cairn.web.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.liusongbo.cairn.web.entity.CairnAccessPolicy;
import org.apache.ibatis.annotations.Mapper;

/** 权限策略表（cairn_access_policy）Mapper。 */
@Mapper
public interface CairnAccessPolicyMapper extends BaseMapper<CairnAccessPolicy> {
}
