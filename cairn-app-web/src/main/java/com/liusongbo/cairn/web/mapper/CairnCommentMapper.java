package com.liusongbo.cairn.web.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.liusongbo.cairn.web.entity.CairnComment;
import org.apache.ibatis.annotations.Mapper;

/** 评论表（cairn_comment）Mapper。 */
@Mapper
public interface CairnCommentMapper extends BaseMapper<CairnComment> {
}
