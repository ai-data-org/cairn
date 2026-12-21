package com.liusongbo.cairn.web.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.liusongbo.cairn.web.entity.CairnDataSource;
import org.apache.ibatis.annotations.Mapper;

/** 数据源注册表（cairn_datasource）Mapper。 */
@Mapper
public interface CairnDataSourceMapper extends BaseMapper<CairnDataSource> {
}
