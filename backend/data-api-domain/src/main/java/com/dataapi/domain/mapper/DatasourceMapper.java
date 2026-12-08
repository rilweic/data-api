package com.dataapi.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataapi.domain.entity.DatasourceEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface DatasourceMapper extends BaseMapper<DatasourceEntity> {

    @Select("SELECT * FROM datasource WHERE id = #{id} AND deleted = 0 FOR UPDATE")
    DatasourceEntity selectByIdForUpdate(@Param("id") Long id);
}
