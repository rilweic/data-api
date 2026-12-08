package com.dataapi.domain.sync;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Redis Pub/Sub payload broadcast after Control Plane transaction commits (ADR-0008).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MetadataSyncEvent {
    private Long version;
    private String domain;
    private Long targetId;
    private String operation;
}
