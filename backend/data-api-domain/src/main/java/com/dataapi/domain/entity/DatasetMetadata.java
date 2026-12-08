package com.dataapi.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("dataset_metadata")
public class DatasetMetadata {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long datasourceId;
    private String datasetName;
    private String datasetType;
    private String schemaSnapshot;
    private String schemaHash;
    private LocalDateTime syncedAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
