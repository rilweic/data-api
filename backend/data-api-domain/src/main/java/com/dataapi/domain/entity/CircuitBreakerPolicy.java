package com.dataapi.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@TableName("circuit_breaker_policy")
public class CircuitBreakerPolicy {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long workspaceId;
    /** DATASOURCE (infra failures only; no slow call) or DATA_API */
    private String targetType;
    private Long targetId;
    private String slidingWindowType;
    private Integer slidingWindowSize;
    private Integer minimumNumberOfCalls;
    private BigDecimal failureRateThreshold;
    /** Only valid when targetType == DATA_API */
    private BigDecimal slowCallRateThreshold;
    /** Only valid when targetType == DATA_API */
    private Integer slowCallDurationMs;
    private Integer waitDurationInOpenMs;
    private Integer permittedCallsInHalfOpen;
    /** FAIL_FAST, STATIC_JSON, STALE_CACHE */
    private String fallbackType;
    private String fallbackPayload;
    private Integer enabled;
    private Long createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    @TableLogic
    private Integer deleted;
}
