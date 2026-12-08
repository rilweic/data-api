package com.dataapi.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataapi.domain.entity.AppCredential;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface AppCredentialMapper extends BaseMapper<AppCredential> {
}
