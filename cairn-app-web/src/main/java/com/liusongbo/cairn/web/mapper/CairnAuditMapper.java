package com.liusongbo.cairn.web.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.liusongbo.cairn.web.entity.CairnAudit;
import org.apache.ibatis.annotations.Mapper;

/** 审计表（cairn_audit）Mapper。 */
@Mapper
public interface CairnAuditMapper extends BaseMapper<CairnAudit> {
}
