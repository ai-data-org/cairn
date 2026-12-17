package com.liusongbo.cairn.web.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.liusongbo.cairn.web.entity.CairnModelVersion;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 模型版本表（cairn_model_version）Mapper。 */
@Mapper
public interface CairnModelVersionMapper extends BaseMapper<CairnModelVersion> {

    /** 当前生效（PUBLISHED）的版本。没有发布过时返回 null。 */
    @Select("SELECT * FROM cairn_model_version WHERE model_id = #{modelId} AND status = 'PUBLISHED' LIMIT 1")
    CairnModelVersion selectPublishedByModelId(@Param("modelId") long modelId);

    /** 模型内最大的版本号；没有版本时返回 0。 */
    @Select("SELECT COALESCE(MAX(version_no), 0) FROM cairn_model_version WHERE model_id = #{modelId}")
    int selectMaxVersionNo(@Param("modelId") long modelId);
}
