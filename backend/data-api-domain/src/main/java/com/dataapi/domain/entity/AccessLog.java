package com.dataapi.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("access_log")
public class AccessLog {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String requestId;
    private LocalDateTime requestedAt;
    private String workspaceCode;
    private Long apiId;
    private Long apiVersionId;
    private String apiVersionTag;
    private Long datasourceId;
    private Long physicalEndpointId;
    private Long appId;
    private Long credId;
    private String appKey;
    private String clientIp;
    private String httpMethod;
    private String requestPath;
    private Integer httpStatus;
    private String errorCode;
    private String governanceOutcome;
    private Integer quotaCharged;
    private Integer totalLatencyMs;
    private Integer queryLatencyMs;
    private Integer rowCount;
    private String errorMessage;
}
