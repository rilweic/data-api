package com.dataapi.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataapi.domain.entity.ApiCategory;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ApiCategoryMapper extends BaseMapper<ApiCategory> {

    @Select("SELECT * FROM api_category WHERE name = #{name} LIMIT 1")
    ApiCategory selectIncludingDeleted(@Param("name") String name);

    @Update("UPDATE api_category SET deleted = 0, description = #{description}, sort_order = #{sortOrder}, created_by = #{operatorId} WHERE id = #{id}")
    int restore(@Param("id") Long id,
                @Param("description") String description,
                @Param("sortOrder") Integer sortOrder,
                @Param("operatorId") Long operatorId);
}
