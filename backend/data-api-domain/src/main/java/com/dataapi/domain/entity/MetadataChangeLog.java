package com.dataapi.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Contiguous metadata change log. Version is explicitly allocated from metadata_sync_sequence (no AUTO_INCREMENT).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("metadata_change_log")
public class MetadataChangeLog {
    @TableId(type = IdType.INPUT)
    private Long version;
    private String domain;
    private Long targetId;
    private String operation;
    private LocalDateTime createdAt;
}
