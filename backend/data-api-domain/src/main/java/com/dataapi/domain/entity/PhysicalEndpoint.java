package com.dataapi.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("physical_endpoint")
public class PhysicalEndpoint {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String fingerprint;
    private String type;
    private String name;
    private Integer maxClusterConcurrent;
    private Integer maxClusterQps;
    private Integer dryRunMaxConcurrent;
    private Integer maxQueryExecutionMs;
    private String status;
    private Long createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    @TableLogic
    private Integer deleted;
}
