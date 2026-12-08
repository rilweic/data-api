package com.dataapi.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataapi.domain.entity.MetadataChangeLog;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface MetadataChangeLogMapper extends BaseMapper<MetadataChangeLog> {

    @Select("SELECT version, domain, target_id, operation, created_at " +
            "FROM metadata_change_log WHERE version > #{fromVersion} ORDER BY version ASC")
    List<MetadataChangeLog> selectAfterVersion(@Param("fromVersion") long fromVersion);
}
