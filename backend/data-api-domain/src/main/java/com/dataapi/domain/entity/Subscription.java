package com.dataapi.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("subscription")
public class Subscription {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long appId;
    private Long apiId;
    private Long apiVersionId;
    private String versionTag;
    /** PENDING, APPROVED, REJECTED, REVOKED, EXPIRED */
    private String status;
    /** SOFT or HARD */
    private String quotaMode;
    private String applyReason;
    private Integer requestedQps;
    private Long requestedDailyQuota;
    private Integer approvedQps;
    private Long approvedDailyQuota;
    private Long approvedMonthlyQuota;
    private Long approverId;
    private String approvalComment;
    private LocalDateTime approvedAt;
    private LocalDateTime expiresAt;
    private Long createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    @TableLogic
    private Integer deleted;
}
