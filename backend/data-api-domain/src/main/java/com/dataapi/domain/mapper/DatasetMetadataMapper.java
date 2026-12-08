package com.dataapi.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataapi.domain.entity.DatasetMetadata;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface DatasetMetadataMapper extends BaseMapper<DatasetMetadata> {
}
