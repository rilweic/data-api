package com.dataapi.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataapi.domain.entity.WorkspaceMember;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface WorkspaceMemberMapper extends BaseMapper<WorkspaceMember> {

    @Select("SELECT * FROM workspace_member WHERE workspace_id = #{workspaceId} AND user_id = #{userId}")
    WorkspaceMember selectIncludingDeleted(@Param("workspaceId") Long workspaceId, @Param("userId") Long userId);

    @Update("UPDATE workspace_member SET role = #{role}, deleted = 0 WHERE id = #{id}")
    int restore(@Param("id") Long id, @Param("role") String role);
}
