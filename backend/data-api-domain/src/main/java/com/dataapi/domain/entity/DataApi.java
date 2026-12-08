package com.dataapi.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("data_api")
public class DataApi {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long workspaceId;
    private String code;
    private String name;
    private String description;
    private String category;
    private String httpMethod;
    private String apiPath;
    private String accessLevel;
    /** Once non-null, workspaceId, httpMethod, and apiPath are permanently frozen */
    private LocalDateTime firstPublishedAt;
    private String driftStatus;
    private String driftDetail;
    private Long createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    @TableLogic
    private Integer deleted;
}
