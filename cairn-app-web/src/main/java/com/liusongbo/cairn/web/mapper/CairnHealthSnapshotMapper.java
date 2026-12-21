package com.liusongbo.cairn.web.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.liusongbo.cairn.web.entity.CairnHealthSnapshot;
import org.apache.ibatis.annotations.Mapper;

/** 体检快照表（cairn_health_snapshot）Mapper。 */
@Mapper
public interface CairnHealthSnapshotMapper extends BaseMapper<CairnHealthSnapshot> {
}
