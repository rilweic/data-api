package com.dataapi.domain.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * Single-row transactional sequence allocator (FOR UPDATE lock inside mutating transaction, ADR-0008).
 */
@Mapper
public interface MetadataSyncSequenceMapper {

    @Select("SELECT current_version FROM metadata_sync_sequence WHERE id = 1 FOR UPDATE")
    Long lockAndGetCurrentVersion();

    @Select("SELECT current_version FROM metadata_sync_sequence WHERE id = 1")
    Long getCurrentVersionReadOnly();

    @Update("UPDATE metadata_sync_sequence SET current_version = #{nextVersion}, updated_at = NOW(3) WHERE id = 1")
    int updateVersion(@Param("nextVersion") long nextVersion);
}
