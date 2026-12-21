package com.liusongbo.cairn.web.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.liusongbo.cairn.web.entity.CairnOntologyVersion;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 本体版本表（cairn_ontology_version）Mapper。 */
@Mapper
public interface CairnOntologyVersionMapper extends BaseMapper<CairnOntologyVersion> {

    /** 当前生效（PUBLISHED）的版本。没有发布过时返回 null。 */
    @Select("SELECT * FROM cairn_ontology_version WHERE ontology_id = #{ontologyId} AND status = 'PUBLISHED' LIMIT 1")
    CairnOntologyVersion selectPublishedByOntologyId(@Param("ontologyId") long ontologyId);

    /** 本体内最大的版本号；没有版本时返回 0。 */
    @Select("SELECT COALESCE(MAX(version_no), 0) FROM cairn_ontology_version WHERE ontology_id = #{ontologyId}")
    int selectMaxVersionNo(@Param("ontologyId") long ontologyId);
}
