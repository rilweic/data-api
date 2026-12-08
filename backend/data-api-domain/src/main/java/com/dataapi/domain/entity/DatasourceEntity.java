package com.dataapi.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("datasource")
public class DatasourceEntity {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long workspaceId;
    private Long physicalEndpointId;
    private String code;
    private String name;
    /** MYSQL or ELASTICSEARCH */
    private String type;
    /** JSON string */
    private String endpointConfig;
    private String username;
    private String secretCiphertext;
    private String secretKeyVersion;
    /** JSON array of allowed physical table/view/index names */
    private String allowedDatasets;
    /** JSON object: clusterMaxConcurrent, connectTimeoutMs, queryTimeoutMs */
    private String budgetConfig;
    /** Incremented whenever allowedDatasets is narrowed to invalidate L1/L2/Stale caches */
    private Long policyEpoch;
    private String status;
    private LocalDateTime lastHealthCheckAt;
    private String lastHealthStatus;
    private Long createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    @TableLogic
    private Integer deleted;
}
