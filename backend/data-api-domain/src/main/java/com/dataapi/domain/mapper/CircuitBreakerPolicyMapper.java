package com.dataapi.domain.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataapi.domain.entity.CircuitBreakerPolicy;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface CircuitBreakerPolicyMapper extends BaseMapper<CircuitBreakerPolicy> {
}
