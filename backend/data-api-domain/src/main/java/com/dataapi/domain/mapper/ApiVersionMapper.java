package com.dataapi.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataapi.domain.entity.ApiVersion;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ApiVersionMapper extends BaseMapper<ApiVersion> {

    @Select("SELECT * FROM api_version WHERE id = #{id} AND deleted = 0 FOR UPDATE")
    ApiVersion selectByIdForUpdate(@Param("id") Long id);

    @Select("SELECT COUNT(1) FROM api_version WHERE datasource_id = #{datasourceId} " +
            "AND status IN ('PUBLISHED', 'DEPRECATED', 'OFFLINE') AND deleted = 0")
    long countFreezeReferencedByDatasource(@Param("datasourceId") Long datasourceId);
}
