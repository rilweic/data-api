package com.dataapi.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@TableName("app_credential")
public class AppCredential {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long appId;
    private String appKey;
    private String appSecretCiphertext;
    private String secretKeyVersion;
    /** ACTIVE, ROTATING, REVOKED */
    private String status;
    private LocalDateTime expiresAt;
    private LocalDateTime lastUsedAt;
    private Long createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    @TableLogic
    private Integer deleted;
}
