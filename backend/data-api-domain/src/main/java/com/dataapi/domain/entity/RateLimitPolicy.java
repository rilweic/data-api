package com.dataapi.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("rate_limit_policy")
public class RateLimitPolicy {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long workspaceId;
    /** PHYSICAL_ENDPOINT, DATASOURCE, DATA_API, CONSUMER_APP, SUBSCRIPTION */
    private String targetType;
    private Long targetId;
    private Integer qpsLimit;
    private Integer burstCapacity;
    private Integer enabled;
    private Long createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    @TableLogic
    private Integer deleted;
}
