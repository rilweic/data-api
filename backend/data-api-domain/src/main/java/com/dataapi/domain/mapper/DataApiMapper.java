package com.dataapi.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataapi.domain.entity.DataApi;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface DataApiMapper extends BaseMapper<DataApi> {
}
