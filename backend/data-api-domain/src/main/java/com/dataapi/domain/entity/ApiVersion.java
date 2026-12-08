package com.dataapi.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("api_version")
public class ApiVersion {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long apiId;
    /** Version-scoped Datasource binding; frozen on publish */
    private Long datasourceId;
    private String versionTag;
    /** DRAFT, PUBLISHED, DEPRECATED, OFFLINE */
    private String status;
    /** WIZARD or TEMPLATE */
    private String queryMode;
    private String datasetName;
    /** JSON array of all physical datasets referenced by this version for pre-cache authorization */
    private String referencedDatasets;
    private String wizardConfig;
    private String queryTemplate;
    private String paramSchema;
    private String responseSchema;
    private String guardrailConfig;
    private String cacheConfig;
    private Long cacheEpoch;
    private String maskingRules;
    private LocalDateTime publishedAt;
    private Long publishedBy;
    private Long createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    @TableLogic
    private Integer deleted;
}
